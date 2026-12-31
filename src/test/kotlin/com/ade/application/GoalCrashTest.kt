package com.ade.application

import com.ade.FakeAgentRunner
import com.ade.FakeCheckRunner
import com.ade.FakeCiRuns
import com.ade.FakePullRequests
import com.ade.FakeWorkerConfiguration
import com.ade.FakeWorkspaceManager
import com.ade.MySqlTestConfiguration
import com.ade.TestGoals
import com.ade.TestLogin
import com.ade.TestProjects
import com.ade.domain.AgentJob
import com.ade.domain.AgentOutcome
import com.ade.domain.AgentResult
import com.ade.domain.AgentUsage
import com.ade.domain.AutoMergePolicy
import com.ade.domain.CancelSignals
import com.ade.domain.CiStatus
import com.ade.domain.Goal
import com.ade.domain.GoalAdvancer
import com.ade.domain.GoalId
import com.ade.domain.GoalIssue
import com.ade.domain.GoalIssues
import com.ade.domain.GoalObstacle
import com.ade.domain.GoalOutcome
import com.ade.domain.GoalPublisher
import com.ade.domain.GoalQuestions
import com.ade.domain.GoalRound
import com.ade.domain.GoalStatus
import com.ade.domain.Mergeability
import com.ade.domain.ModelUsage
import com.ade.domain.Project
import com.ade.domain.ProjectCatalog
import com.ade.domain.Publication
import com.ade.domain.PullRequestSnapshot
import com.ade.domain.PullRequestState
import com.ade.domain.RepositoryRef
import com.ade.domain.ReviewMode
import com.ade.domain.SubmissionKey
import com.ade.domain.Task
import com.ade.domain.TaskId
import com.ade.domain.TaskNotRetryableException
import com.ade.domain.TaskOrder
import com.ade.domain.TaskStatus
import com.ade.domain.TaskSubmitter
import com.ade.domain.Viewer
import com.ade.storage.GoalRepository
import com.ade.storage.ProjectRepository
import com.ade.storage.TaskRepository
import com.ade.testAgent
import java.math.BigDecimal
import java.sql.SQLTransientConnectionException
import java.time.Instant
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.beans.factory.config.BeanPostProcessor
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Import
import org.springframework.context.annotation.Primary
import org.springframework.dao.DataAccessResourceFailureException
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.jdbc.datasource.DriverManagerDataSource
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.TransactionStatus
import org.springframework.transaction.support.TransactionTemplate
import org.testcontainers.mysql.MySQLContainer

// Goal을 옮기다 어디에서 서버가 죽거나 두 일이 겹쳐도, 이슈와 작업이 하나씩만 생기고 멈춘 채로 남지 않는지. agent와 git, GitHub는 가짜이고 나머지는 모두 진짜다.
@Tag("db")
@Import(MySqlTestConfiguration::class, FakeWorkerConfiguration::class, TestProjects::class, TestLogin::class, TestGoals::class, GoalCrashTest.Crashes::class)
@SpringBootTest(properties = ["ade.mode=app", "ade.app.operator-id=7", "ade.worker.enabled=true", "ade.worker.initial-delay=1h"])
class GoalCrashTest(
    @param:Autowired private val testProjects: TestProjects,
    @param:Autowired private val testGoals: TestGoals,
    @param:Autowired private val crash: CrashPoint,
    @param:Autowired private val gitHub: FakeGoalIssues,
    @param:Autowired private val registerAgent: RegisterAgent,
    @param:Autowired private val saveAutoMerge: SaveAutoMerge,
    @param:Autowired private val startGoal: StartGoal,
    @param:Autowired private val stopGoal: StopGoal,
    @param:Autowired private val advanceGoals: AdvanceGoals,
    @param:Autowired private val runNextTask: RunNextTask,
    @param:Autowired private val retryTask: RetryTask,
    @param:Autowired private val openPendingPullRequests: OpenPendingPullRequests,
    @param:Autowired private val trackPullRequests: TrackPullRequests,
    @param:Autowired private val recoverAbandonedTasks: RecoverAbandonedTasks,
    @param:Autowired private val recoverInterruptedTasks: RecoverInterruptedTasks,
    @param:Autowired private val goalAdvancer: GoalAdvancer,
    @param:Autowired private val goalPublisher: GoalPublisher,
    @param:Autowired private val goalQuestions: GoalQuestions,
    @param:Autowired private val goalRepository: GoalRepository,
    @param:Autowired private val projectRepository: ProjectRepository,
    @param:Autowired private val taskRepository: TaskRepository,
    @param:Autowired private val taskSubmitter: TaskSubmitter,
    @param:Autowired private val projectCatalog: ProjectCatalog,
    @param:Autowired private val cancelSignals: CancelSignals,
    @param:Autowired private val agentRunner: FakeAgentRunner,
    @param:Autowired private val checkRunner: FakeCheckRunner,
    @param:Autowired private val workspaceManager: FakeWorkspaceManager,
    @param:Autowired private val pullRequests: FakePullRequests,
    @param:Autowired private val ciRuns: FakeCiRuns,
    @param:Autowired private val transactionTemplate: TransactionTemplate,
    @param:Autowired private val mysql: MySQLContainer,
    @param:Autowired private val jdbcClient: JdbcClient,
) {
    private val viewer: Viewer = testProjects.viewer()
    private lateinit var project: Project
    private var key = SubmissionKey("key")
    private var goalId: GoalId? = null

    // 작업마다 연 PR.
    private val opened: MutableMap<String, String> = ConcurrentHashMap()

    // 나누는 agent가 차례로 낼 답.
    private val plans: ArrayDeque<String> = ArrayDeque()

    @BeforeEach
    fun start() {
        clean()
        jdbcClient.sql("update project set state = 'ARCHIVED'").update()
        agentRunner.reset()
        checkRunner.reset()
        workspaceManager.reset()
        pullRequests.reset()
        ciRuns.reset()
        gitHub.reset()
        opened.clear()
        goalId = null
        registerAgent.execute(testAgent())
        project = testProjects.create(viewer)
        // 켜지 않으면 PR이 병합된 것을 읽기 전에 죽었을 때, 사람이 병합할 PR이 남았다고 한 번 더 묻는다.
        saveAutoMerge.execute(viewer, project.id, AutoMergePolicy.DEFAULT.copy(mode = ReviewMode.MERGE, goalOnly = true))
        key = SubmissionKey(UUID.randomUUID().toString())
        ciRuns.status = { CiStatus.PASSED }
        pullRequests.find = { task: Task -> opened[task.id.value] }
        pullRequests.open = { task: Task ->
            check(task.id.value !in opened) { "PR을 두 번 연다: ${task.issueNumber}" }
            "https://github.com/octo/sample/pull/${opened.size + 201}".also { opened[task.id.value] = it }
        }
        // 사람이 바로 병합했다.
        pullRequests.read = {
            PullRequestSnapshot(
                PullRequestState.MERGED, FakePullRequests.HEAD, FakePullRequests.OPENED_AT, Instant.now(), Instant.now(),
                conflicted = false, baseBranch = "main", mergeability = Mergeability.READY, mergeCommit = FakePullRequests.MERGE_COMMIT,
            )
        }
        plan(ISSUES)
        agentRunner.behavior = { job: AgentJob ->
            // 서버가 죽어 다시 실행하면 같은 답을 낸다. 나누는 작업의 prompt에만 답의 모양이 있다.
            val answer: String = if ("\"outcome\"" in job.prompt) plans[minOf(rounds() - 1, plans.size - 1)] else "고쳤다"
            AgentResult(AgentOutcome.SUCCEEDED, finalResponse = answer, usage = AgentUsage(listOf(ModelUsage("some-model", 1, 1, 0, 0, BigDecimal("0.1"))), complete = true))
        }
    }

    // 같은 DB를 쓰는 다른 테스트에 남기지 않는다.
    @AfterEach
    fun clean() {
        crash.disarm()
        testGoals.clean()
        listOf(
            "restored_task", "restoration", "submission_key", "auto_merge", "project_auto_merge", "task_attempt_check", "task_attempt_usage", "task_attempt_quota", "task_attempt",
            "issue_request", "issue_watch", "reply", "pull_request", "task_fix", "task_prior", "task",
        ).forEach { jdbcClient.sql("delete from $it").update() }
    }

    @Test
    @DisplayName("DB에 저장하거나 GitHub에 쓰는 어느 자리에서 서버가 죽거나 답을 잃어도, 그러지 않은 것과 같은 결과로 끝난다")
    fun survivesFailureAnywhere() {
        val failures: MutableList<String> = mutableListOf()
        // 저장하기 앞에서 죽은 것은 하나 앞의 것을 저장한 뒤에 죽은 것과 같다. 뒤에서는 죽지 않고, 저장했는데 답만 받지 못한 것으로 한다.
        for (isKill: Boolean in listOf(true, false)) {
            var point = 1
            while (true) {
                start()
                plan(QUESTION, ISSUES, DONE)
                crash.arm(point, isKill)
                val result: String = runCatching { driveToTheEnd() }.getOrElse { it.toString() }
                if (crash.isArmed) break
                if (result != EXPECTED) failures += "${if (isKill) "죽음" else "답을 잃음"} $point(${crash.place}): $result"
                point++
            }
            assertTrue(point > 90, "실패한 자리가 너무 적다: $point")
        }
        assertEquals(emptyList<String>(), failures)
    }

    @Test
    @DisplayName("멈추는 사이의 어느 자리에서 서버가 죽어도 남은 작업을 취소하고 Goal의 이슈를 닫는다")
    fun survivesCrashWhileStopping() {
        var point = 1
        while (true) {
            start()
            begin()
            tick()
            tick(runs = false)
            assertEquals(2, count("task where kind = 'CHANGE' and status = 'QUEUED'"))
            crash.arm(point, isKill = true)
            repeat(4) {
                guarded { stopGoal.execute(viewer, project.id, read().id) }
                tick()
            }
            if (crash.isArmed) break
            assertEquals("STOPPED 0 [101]", "${read().status} ${count("task where status in ('QUEUED', 'RUNNING')")} ${gitHub.closed}", "$point(${crash.place})")
            point++
        }
        assertTrue(point > 5, "죽은 자리가 너무 적다: $point")
    }

    @Test
    @DisplayName("이슈를 만들었는지 모르는 채로 멈춰도 찾아서 닫는다")
    fun closesUnknownIssueAfterStop() {
        begin()
        gitHub.onCreate = { throw Crash() }
        guarded { advanceGoals.execute() }
        gitHub.onCreate = {}
        assertEquals("1 null", "${gitHub.issues.size} ${read().issue.number}")
        stopGoal.execute(viewer, project.id, read().id)
        repeat(3) { tick() }
        assertEquals(setOf(101), gitHub.closed)
        assertEquals(1, gitHub.issues.size)
    }

    @Test
    @DisplayName("기준 branch가 바뀌어 닫은 바퀴의 답은 늦게 와도 쓰지 않는다")
    fun ignoresAnswerOfClosedRound() {
        // 바퀴를 닫기만 했을 때와, 남은 나누는 작업까지 취소했을 때.
        listOf(1 to "NO_CHANGES", 2 to "CANCELED").forEach { (steps, ended) ->
            start()
            begin()
            tick(runs = false)
            plan(ISSUES, DONE)
            // 나누는 agent가 도는 사이에 기준 branch가 바뀌고, 사람이 새 branch에서 계속하라고 했다.
            val behavior: (AgentJob) -> AgentResult = agentRunner.behavior
            agentRunner.behavior = {
                agentRunner.behavior = behavior
                projectRepository.setActiveRevision(project.id, testProjects.addRevision(project, baseBranch = "develop").id)
                advanceGoals.execute()
                testGoals.answer(read(), GoalObstacle.BASE_BRANCH.carryOn)
                repeat(steps) { goalAdvancer.advance(read().id) }
                AgentResult(AgentOutcome.SUCCEEDED, finalResponse = ISSUES)
            }
            runNextTask.execute()
            assertEquals(listOf(ended), jdbcClient.sql("select status from task").query(String::class.java).list())
            assertEquals(emptyList<GoalIssue>(), goalRepository.findIssues(read().id))
            repeat(3) { tick() }
            assertEquals("DONE 2", "${read().status} ${read().round}")
        }

        // 닫은 바퀴의 나누는 작업은 다시 맡기지도 못한다.
        val goal: Goal = testGoals.create(viewer, project, round = 1)
        val closed = TaskId(testProjects.insertTask(project, "FAILED", issue = 100))
        jdbcClient.sql("update task set kind = 'PLAN', goal_id = ? where id = ?").params(goal.id.value, closed.value).update()
        goalRepository.appendRound(GoalRound(goal.id, 1, closed, outcome = null, summary = null, findings = emptyList(), baseCommit = null, createdAt = Instant.now(), plannedAt = null, closedAt = Instant.now()))
        assertThrows<TaskNotRetryableException> { retryTask.execute(closed, viewer) }
    }

    @Test
    @DisplayName("멈추라고 답한 바로 뒤에 다른 질문이 생겨도 멈춘다")
    fun stopsEvenIfAskedAgain() {
        begin()
        tick(runs = false)
        plan(QUESTION)
        val behavior: (AgentJob) -> AgentResult = agentRunner.behavior
        agentRunner.behavior = { job: AgentJob ->
            projectRepository.setActiveRevision(project.id, testProjects.addRevision(project, baseBranch = "develop").id)
            advanceGoals.execute()
            // 답은 다음에 볼 때 따른다. 그전에 나누는 agent가 끝나 새로 묻는다.
            testGoals.answer(read(), GoalObstacle.STOP)
            behavior(job)
        }
        runNextTask.execute()
        tick()
        assertEquals(GoalStatus.STOPPED, read().status)
    }

    @Test
    @DisplayName("두 서버가 함께 같은 이슈를 만들려 해도 하나만 만든다")
    fun publishesOnceFromTwoServers() {
        val goal: Goal = testGoals.create(viewer, project)
        val issue: GoalIssue = testGoals.addIssue(goal, issueNumber = null)
        // 다른 서버가 만들라고 하기 바로 앞에 때를 적는 중이다.
        val late: CompletableFuture<Publication> = checkNotNull(
            transactionTemplate.execute {
                goalRepository.lock(goal.id)
                CompletableFuture.supplyAsync { goalPublisher.publish(goal, issue) }.also {
                    Thread.sleep(500)
                    goalRepository.updateIssue(issue.copy(issue = issue.issue.copy(requestedAt = Instant.now())))
                }
            },
        )
        assertEquals(Publication.Pending, late.get(10, TimeUnit.SECONDS))
        assertEquals(0, gitHub.issues.size)
    }

    @Test
    @DisplayName("Goal이 맡기는 것과 사람이 맡기는 것이 겹쳐도 서로를 기다리지 않고, 작업은 하나만 생긴다")
    fun submitsWithoutDeadlock() {
        val goal: Goal = testGoals.create(viewer, project, round = 1).also { goalId = it.id }
        goalRepository.appendRound(GoalRound(goal.id, 1, TaskId("tsk_plan"), GoalOutcome.ISSUES, "나눴다", emptyList(), null, Instant.now(), Instant.now(), null))
        testGoals.addIssue(goal, issueNumber = 101)
        val before: Int = deadlocks()
        // 사람의 작업을 넣고 Goal을 잠그기 전이다.
        val advanced: MutableList<CompletableFuture<Boolean>> = mutableListOf()
        val order = TaskOrder(projectCatalog.getReady(project.ref), 101, scope = null, instruction = "이렇게 한다", agentName = "kotlin-backend", after = emptyList())
        taskSubmitter.submit(order, after = {
            advanced += CompletableFuture.supplyAsync { goalAdvancer.advance(goal.id) }
            Thread.sleep(500)
        })
        assertFalse(advanced.single().get(10, TimeUnit.SECONDS))
        assertEquals(1, count("task"))
        assertTrue(goalAdvancer.advance(goal.id))
        assertEquals(1, count("task"))
        assertEquals(before, deadlocks())
    }

    @Test
    @DisplayName("백업한 뒤에 만든 Goal의 이슈를 되살린 서버가 다시 만들지 않는다")
    fun findsGoalIssueAfterRestore() {
        begin()
        // 백업은 이슈를 만들기 전의 것이다.
        gitHub.create(project.ref, "제목", "<!-- ade:${read().id.value} -->\n본문")
        jdbcClient.sql("insert into restoration (restored_at) values (now(6))").update()
        recoverInterruptedTasks.execute()
        tick()
        testGoals.answer(read(), GoalObstacle.RESTORED.carryOn)
        repeat(2) { tick(runs = false) }
        assertEquals("1 101", "${gitHub.issues.size} ${read().issue.number}")
    }

    @Test
    @DisplayName("사람에게 묻고 있던 작업도 Goal을 멈추면 취소한다")
    fun cancelsAskedTasks() {
        begin()
        tick()
        tick(runs = false)
        jdbcClient.sql("update task set status = 'ASKED' where issue_number = 102").update()
        stopGoal.execute(viewer, project.id, read().id)
        assertEquals(listOf("CANCELED", "CANCELED"), jdbcClient.sql("select status from task where kind = 'CHANGE'").query(String::class.java).list())
    }

    // MySQL이 서로를 기다린다고 보아 끊은 트랜잭션의 수. 관리자만 읽을 수 있다.
    private fun deadlocks(): Int = JdbcClient.create(DriverManagerDataSource(mysql.jdbcUrl, "root", mysql.password))
        .sql("select count from information_schema.innodb_metrics where name = 'lock_deadlocks'").query(Int::class.java).single()

    // 이야기 하나를 끝까지 한다. 도중에 죽으면 서버를 다시 켠다.
    private fun driveToTheEnd(): String {
        var ticks = 0
        while (goalId == null || !read().status.isEnded || gitHub.closed.size < gitHub.issues.size) {
            if (++ticks > 40) return "끝나지 않는다: ${describe()}"
            if (goalId == null) {
                guarded { begin() }
                continue
            }
            if (goalQuestions.findAll(checkNotNull(goalId)).lastOrNull()?.isOpen == true) guarded { testGoals.answer(read(), "화면") }
            tick()
        }
        return describe()
    }

    private fun describe(): String = goalId?.let {
        "${read().status} ${read().round} 이슈 ${gitHub.issues.size} 작업 ${count("task where kind = 'PLAN'")}+${count("task where kind = 'CHANGE'")} PR ${opened.size} 질문 ${count("inquiry")} 답글 ${count("reply")}"
    } ?: "시작하지 못했다"

    private fun begin() {
        goalId = startGoal.execute(viewer, project.id, key, "로그인에 실패하면 이유를 보여 준다").goal.id
    }

    // 저절로 도는 일을 한 번씩 한다. 만들었는지 모르는 이슈는 그사이 3분이 지난 것으로 한다.
    private fun tick(runs: Boolean = true) {
        listOf("goal", "goal_issue").forEach { jdbcClient.sql("update $it set issue_requested_at = date_sub(issue_requested_at, interval 3 minute) where issue_number is null").update() }
        guarded { advanceGoals.execute() }
        if (runs) guarded { while (runNextTask.execute()) Unit }
        guarded { recoverAbandonedTasks.execute() }
        guarded { openPendingPullRequests.execute() }
        guarded { trackPullRequests.execute() }
    }

    private fun guarded(action: () -> Unit) {
        try {
            action()
        } catch (_: Broken) {
            // 다음에 다시 한다.
        } catch (_: Crash) {
            // 멈추라는 신호는 메모리에만 있어 서버를 다시 켜면 없다.
            taskRepository.find(TaskStatus.QUEUED).plus(taskRepository.find(TaskStatus.RUNNING)).forEach { task -> cancelSignals.find(task.id)?.let { cancelSignals.close(task.id, it) } }
            recoverInterruptedTasks.execute()
        }
    }

    private fun plan(vararg answers: String) {
        plans.clear()
        plans += answers
    }

    private fun rounds(): Int = goalRepository.findRounds(checkNotNull(goalId)).size

    private fun read(): Goal = checkNotNull(goalRepository.find(checkNotNull(goalId)))

    private fun count(from: String): Int = jdbcClient.sql("select count(*) from $from").query(Int::class.java).single()

    // 서버가 죽은 것. Exception이 아니라, 오류를 받아 이어 가는 곳에서 잡히지 않는다.
    class Crash : Error("서버가 죽었다")

    // 저장했는데 답을 받지 못한 것.
    class Broken : DataAccessResourceFailureException("DB에 닿지 않는다", SQLTransientConnectionException("닿지 않는다"))

    // 몇 번째로 저장하거나 GitHub에 쓰는 자리에서 실패할지.
    class CrashPoint {
        private var left = 0
        private var isKill = true

        @Volatile
        var isArmed = false
            private set

        // 어디서 저장하던 중이었는지.
        @Volatile
        var place: String = ""
            private set

        // isKill이면 그 자리의 앞에서 죽고, 아니면 한 뒤에 답을 잃는다.
        fun arm(point: Int, isKill: Boolean) {
            left = point
            this.isKill = isKill
            isArmed = true
        }

        fun disarm() {
            isArmed = false
        }

        fun <T> pass(name: String, onKill: () -> Unit = {}, action: () -> T): T {
            val hits: Boolean = isArmed && --left == 0
            if (!hits) return action()
            isArmed = false
            place = "$name ${Throwable().stackTrace.firstOrNull { it.className.startsWith("com.ade.") && "GoalCrashTest" !in it.className }}"
            if (isKill) {
                onKill()
                throw Crash()
            }
            action()
            throw Broken()
        }
    }

    class FakeGoalIssues(private val crash: CrashPoint) : GoalIssues {
        // 번호마다 본문.
        val issues: MutableMap<Int, String> = ConcurrentHashMap()
        val closed: MutableSet<Int> = ConcurrentHashMap.newKeySet()

        // 만든 뒤 번호를 돌려주기 전에 할 일.
        @Volatile
        var onCreate: () -> Unit = {}

        fun reset() {
            onCreate = {}
            issues.clear()
            closed.clear()
        }

        override fun create(repository: RepositoryRef, title: String, body: String): Int = crash.pass("이슈 만들기") { (101 + issues.size).also { issues[it] = body } }.also { onCreate() }

        override fun findByMark(repository: RepositoryRef, mark: String, since: Instant): Int? = issues.filterValues { it.startsWith(mark) }.keys.minOrNull()

        override fun close(repository: RepositoryRef, number: Int, done: Boolean) = crash.pass("이슈 닫기") { closed += number }
    }

    // commit하는 자리마다 실패할 수 있게 한다.
    @TestConfiguration(proxyBeanMethods = false)
    class Crashes {
        @Bean
        @Primary
        fun fakeGoalIssues(crash: CrashPoint): FakeGoalIssues = FakeGoalIssues(crash)

        companion object {
            private val CRASH = CrashPoint()

            @Bean
            @JvmStatic
            fun crashPoint(): CrashPoint = CRASH

            @Bean
            @JvmStatic
            fun crashingTransactions(): BeanPostProcessor = object : BeanPostProcessor {
                override fun postProcessAfterInitialization(bean: Any, beanName: String): Any = if (bean !is PlatformTransactionManager) bean else object : PlatformTransactionManager by bean {
                    override fun commit(status: TransactionStatus) = if (!status.isNewTransaction) bean.commit(status) else CRASH.pass("저장", onKill = { bean.rollback(status) }) { bean.commit(status) }
                }
            }
        }
    }

    companion object {
        private const val EXPECTED = "DONE 3 이슈 3 작업 3+2 PR 2 질문 1 답글 3"
        private const val QUESTION = """{"requirements": ["보여 준다"], "summary": "정할 것이 있다", "outcome": "QUESTION", "question": {"text": "어디에 알릴까?", "options": ["화면", "메일"], "recommended": 1, "reason": "쉽다"}}"""
        private const val ISSUES =
            """{"requirements": ["보여 준다"], "summary": "둘로 나눴다", "outcome": "ISSUES", "findings": [{"requirement": 1, "met": false}],
                "issues": [{"title": "하나", "body": "본문", "doneWhen": ["통과한다"]}, {"title": "둘", "body": "본문", "doneWhen": ["통과한다"], "after": 1}]}"""
        private const val DONE = """{"requirements": ["보여 준다"], "summary": "다 됐다", "outcome": "DONE", "findings": [{"requirement": 1, "met": true, "evidence": ["README.md:1 적혀 있다"]}]}"""
    }
}
