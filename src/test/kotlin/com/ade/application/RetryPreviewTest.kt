package com.ade.application

import com.ade.FakeAgentRunner
import com.ade.FakeCheckRunner
import com.ade.FakePullRequests
import com.ade.FakeWorkerConfiguration
import com.ade.FakeWorkspaceManager
import com.ade.MySqlTestConfiguration
import com.ade.TestGoals
import com.ade.TestLogin
import com.ade.TestProjects
import com.ade.api.ui.RetryDetail
import com.ade.domain.AgentOutcome
import com.ade.domain.AgentResult
import com.ade.domain.AgentUsage
import com.ade.domain.AnotherTaskActiveException
import com.ade.domain.CheckResult
import com.ade.domain.FailureCause
import com.ade.domain.GitHubSite
import com.ade.domain.Goal
import com.ade.domain.GoalStatus
import com.ade.domain.ModelUsage
import com.ade.domain.Project
import com.ade.domain.ProjectCatalog
import com.ade.domain.ProjectHold
import com.ade.domain.RetryPreview
import com.ade.domain.RetryStart
import com.ade.domain.Task
import com.ade.domain.TaskDetail
import com.ade.domain.TaskId
import com.ade.domain.TaskKind
import com.ade.domain.TaskNotRetryableException
import com.ade.domain.TaskOrder
import com.ade.domain.TaskSubmitter
import com.ade.domain.Viewer
import com.ade.storage.GoalRepository
import com.ade.storage.TaskRepository
import com.ade.testAgent
import java.math.BigDecimal
import java.time.Instant
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.jdbc.core.simple.JdbcClient

// 다시 맡기기 전에 보여 주는 것이 실제로 다시 맡겼을 때와 같은지. agent와 GitHub는 가짜다.
@Tag("db")
@Import(MySqlTestConfiguration::class, FakeWorkerConfiguration::class, TestProjects::class, TestLogin::class, TestGoals::class)
@SpringBootTest(properties = ["ade.mode=app", "ade.app.operator-id=7", "ade.worker.enabled=true", "ade.worker.initial-delay=1h"])
class RetryPreviewTest(
    @param:Autowired private val testProjects: TestProjects,
    @param:Autowired private val testGoals: TestGoals,
    @param:Autowired private val projectCatalog: ProjectCatalog,
    @param:Autowired private val goalRepository: GoalRepository,
    @param:Autowired private val taskRepository: TaskRepository,
    @param:Autowired private val taskSubmitter: TaskSubmitter,
    @param:Autowired private val registerAgent: RegisterAgent,
    @param:Autowired private val getTask: GetTask,
    @param:Autowired private val retryTask: RetryTask,
    @param:Autowired private val cancelTask: CancelTask,
    @param:Autowired private val runNextTask: RunNextTask,
    @param:Autowired private val agentRunner: FakeAgentRunner,
    @param:Autowired private val checkRunner: FakeCheckRunner,
    @param:Autowired private val workspaceManager: FakeWorkspaceManager,
    @param:Autowired private val pullRequests: FakePullRequests,
    @param:Autowired private val site: GitHubSite,
    @param:Autowired private val jdbcClient: JdbcClient,
) {
    private val viewer: Viewer = testProjects.viewer()
    private val project: Project by lazy { testProjects.create(viewer) }

    @BeforeEach
    fun start() {
        clean()
        jdbcClient.sql("update project set state = 'ARCHIVED'").update()
        agentRunner.reset()
        checkRunner.reset()
        workspaceManager.reset()
        pullRequests.reset()
        registerAgent.execute(testAgent(resource = "claude-main"))
        answer("1")
    }

    // 같은 DB를 쓰는 다른 테스트에 남기지 않는다.
    @AfterEach
    fun clean() {
        testGoals.clean()
        listOf("task_attempt_check", "task_attempt_usage", "task_attempt_quota", "task_attempt", "issue_request", "issue_watch", "reply", "pull_request", "task_fix", "task_prior", "task")
            .forEach { jdbcClient.sql("delete from $it").update() }
    }

    @Test
    @DisplayName("상한을 다 쓴 작업을 다시 맡기면 쓸 수 있는 금액은 처음과 같다. 보여 준 뒤의 작업이 실제로 이 작업을 기다린다")
    fun followsAfterBudget() {
        val task: TaskId = submit(1)
        answer("6")
        checkRunner.behavior = { CheckResult(false, "exit 1") }
        while (status(task) == "QUEUED") runNextTask.execute()
        assertEquals("FAILED BUDGET", "${status(task)} ${read(task).failureCause}")

        // 다시 맡긴 이슈의 새 작업도 멈추면, 그것을 기다리던 작업은 옛 작업을 다시 맡길 때 옛 작업을 기다린다.
        val replacing: TaskId = submit(1)
        val moving: TaskId = submit(3, after = replacing)
        val canceled: TaskId = submit(4, after = replacing)
        listOf(replacing, canceled).forEach { cancelTask.execute(it, viewer) }
        val waiting: TaskId = submit(2, after = task)
        val preview: RetryPreview = preview(task)
        assertAmount("5", preview.limitUsd)
        assertAmount("5", preview.usableUsd)
        assertFalse(preview.isLimitedByGoal)
        val followers: Map<TaskId, Boolean> = preview.followers.associate { it.task.id to it.moves }
        assertEquals(mapOf(waiting to false, moving to true), followers)
        // 읽기만 하고 바꾸지 않는다.
        assertEquals(listOf(replacing), read(moving).after)

        retryTask.execute(task, viewer)
        assertEquals(followers.keys, waitingFor(task))
        assertNull(getTask.execute(task, viewer).retry)
        assertThrows(TaskNotRetryableException::class.java) { retryTask.execute(task, viewer) }

        answer("1")
        checkRunner.reset()
        runNextTask.execute()
        assertEquals("PR_OPENED", status(task))
    }

    @Test
    @DisplayName("agent가 끝낸 결과가 남아 있으면 검증부터 한다고 하고, 다시 맡겨도 agent를 실행하지 않는다. 작업 공간이 지워졌으면 처음부터다")
    fun startsFromResult() {
        val task: TaskId = submit(1)
        // agent는 끝났고 push하지 못했다.
        workspaceManager.push = { error("push하지 못했다") }
        runNextTask.execute()
        assertEquals("FAILED PUSH_FAILED", "${status(task)} ${read(task).failureCause}")
        assertEquals(RetryStart.RESULT, preview(task).start)
        assertEquals("\$1.00 (추정). 에이전트가 끝낸 결과가 남아 있어 검증부터 합니다. 통과하면 에이전트를 다시 실행하지 않습니다.", shown(task).let { "${it.spent} ${it.start}" })
        workspaceManager.remaining.clear()
        assertEquals(RetryStart.ANEW, preview(task).start)

        workspaceManager.remaining += task.value
        workspaceManager.push = { true }
        val ran: Int = agentRunner.ran.size
        retryTask.execute(task, viewer)
        runNextTask.execute()
        assertEquals("PR_OPENED $ran", "${status(task)} ${agentRunner.ran.size}")
    }

    @Test
    @DisplayName("검증을 통과하지 못해 고친 것이 남아 있으면 이어서 한다고 하고, 실제로 이어받는다")
    fun startsFromChanges() {
        val task: TaskId = submit(1)
        checkRunner.behavior = { CheckResult(false, "exit 1") }
        while (status(task) == "QUEUED") runNextTask.execute()
        assertEquals("FAILED CHECK_FAILED", "${status(task)} ${read(task).failureCause}")
        assertEquals(RetryStart.CHANGES, preview(task).start)

        checkRunner.reset()
        workspaceManager.keptChanges.clear()
        retryTask.execute(task, viewer)
        runNextTask.execute()
        assertEquals("PR_OPENED ${listOf(task.value)}", "${status(task)} ${workspaceManager.keptChanges}")
    }

    @Test
    @DisplayName("PR을 고치다 실패한 작업은 앞의 결과가 남아 있어도 그 PR에서 다시 고친다")
    fun startsFixAnew() {
        val task: TaskId = submit(1)
        runNextTask.execute()
        assertEquals("PR_OPENED", status(task))
        jdbcClient.sql("insert into task_fix (task_id, fix_number, kind, head_commit, failed_jobs, failure_log, created_at) values (?, 1, 'CI', 'c1', 'build', 'log', utc_timestamp(6))").param(task.value).update()
        jdbcClient.sql("update task set status = 'FAILED', failure_cause = 'AGENT', fix_number = 1").update()
        workspaceManager.remaining += task.value
        assertEquals(RetryStart.ANEW, preview(task).start)

        val ran: Int = agentRunner.ran.size
        retryTask.execute(task, viewer)
        runNextTask.execute()
        assertEquals(ran + 1, agentRunner.ran.size)
        assertEquals(listOf("c1"), workspaceManager.startedFrom)
    }

    @Test
    @DisplayName("멈춰 둔 프로젝트의 작업은 다시 맡겨도 프로젝트를 다시 시작할 때까지 기다린다. 다시 맡기려면 먼저 끝나야 하는 작업도 그렇다")
    fun waits() {
        val prior: TaskId = submit(1)
        val task: TaskId = submit(2, after = prior)
        cancelTask.execute(task, viewer)
        assertEquals(prior, preview(task).after.single().task.id)
        assertEquals(listOf("앞의 작업(#1)이 끝난 뒤에 시작합니다."), shown(task).holds)
        cancelTask.execute(prior, viewer)
        assertEquals(emptyList<Any>(), preview(prior).after)

        jdbcClient.sql("update project set state = 'PAUSED' where id = ?").param(project.id.value).update()
        val detail: TaskDetail = getTask.execute(prior, viewer)
        assertEquals("PAUSED ANEW", "${detail.hold} ${detail.retry?.start}")
        assertEquals(listOf("프로젝트를 멈춰 두어, 다시 시작한 뒤에 실행합니다."), shown(prior).holds)
        retryTask.execute(prior, viewer)
        assertFalse(runNextTask.execute())
        assertEquals(ProjectHold.PAUSED, getTask.execute(prior, viewer).wait?.hold)
        jdbcClient.sql("update project set state = 'READY' where id = ?").param(project.id.value).update()
        assertTrue(runNextTask.execute())
    }

    @Test
    @DisplayName("Goal의 작업은 Goal에 남은 금액까지만 쓴다. 상한에 닿았으면 기다리고, 끝난 Goal이면 거기서 빠져 새 상한을 다 쓴다")
    fun followsGoal() {
        val goal: Goal = testGoals.create(viewer, project, budgetUsd = BigDecimal("4"), round = 1).also { testGoals.addIssue(it, 1, issueNumber = 1) }
        val task: TaskId = submit(1)
        answer("1.5", AgentOutcome.FAILED)
        runNextTask.execute()
        assertEquals("FAILED ${FailureCause.AGENT}", "${status(task)} ${read(task).failureCause}")
        val limited: RetryPreview = preview(task)
        assertTrue(limited.isLimitedByGoal)
        assertAmount("2.5", limited.usableUsd)
        assertEquals("false false", "${limited.leavesGoal} ${limited.waitsForGoal}")
        assertEquals("\$2.50 (추정). 속한 목표에 남은 비용입니다.", shown(task).limit)

        move(goal, GoalStatus.LIMITED)
        val held: List<String> = listOf("속한 목표가 상한에 닿았거나 바뀐 지시에 맞추는 중이라, 목표를 이어 갈 때 실행합니다.")
        assertEquals(held, shown(task).holds)

        move(goal, GoalStatus.ACTIVE)
        assertEquals(emptyList<String>(), shown(task).holds)
        jdbcClient.sql("update goal set revising_since = utc_timestamp(6)").update()
        assertEquals(held, shown(task).holds)

        move(goal, GoalStatus.STOPPED)
        val left: RetryPreview = preview(task)
        assertEquals("true false false", "${left.leavesGoal} ${left.waitsForGoal} ${left.isLimitedByGoal}")
        assertTrue(checkNotNull(shown(task).goal).startsWith("속한 목표가 끝나, 따로 맡긴 작업이 됩니다."))
        assertNull(retryTask.execute(task, viewer).goalId)
    }

    @Test
    @DisplayName("모델을 부르고 얼마를 썼는지 읽지 못했으면 모른다고 한다. 부르기 전에 끝난 것은 쓴 것이 없다. 에이전트의 한 번 상한이 더 적으면 함께 적는다")
    fun showsCosts() {
        val task: TaskId = submit(1)
        agentRunner.behavior = { AgentResult(AgentOutcome.FAILED, failureReason = "시작하지 못했다", agentStarted = false) }
        runNextTask.execute()
        assertEquals("아직 쓴 것이 없습니다.", shown(task).spent)

        registerAgent.execute(testAgent(resource = "claude-main", budgetUsd = BigDecimal("2")))
        retryTask.execute(task, viewer)
        agentRunner.behavior = { AgentResult(AgentOutcome.FAILED, failureReason = "끊겼다") }
        runNextTask.execute()
        assertEquals("쓴 비용을 알 수 없습니다.", shown(task).spent)
        assertEquals("\$5.00 (추정). 앞에서 쓴 것과 따로 새로 셉니다. 한 번 실행할 때는 에이전트의 상한에 따라 많아야 \$2.00까지 씁니다.", shown(task).limit)

        // 이어 맡을 에이전트가 더 쓸 수 있으면 그만큼까지다.
        registerAgent.execute(testAgent(name = "backup", resource = "anthropic-key", budgetUsd = BigDecimal("4")))
        registerAgent.execute(testAgent(resource = "claude-main", budgetUsd = BigDecimal("2"), fallback = "backup"))
        assertTrue("많아야 \$4.00까지" in shown(task).limit)

        // 다시 맡겨도 실행할 수 없는 에이전트면 그렇게 말하고, 실제로 실패한다.
        registerAgent.execute(testAgent(resource = "claude-main", allowedTools = listOf("Read")))
        assertTrue("코드를 고칠 도구가 없어 그대로는 또 실패합니다." in shown(task).holds.single())
        retryTask.execute(task, viewer)
        runNextTask.execute()
        assertEquals("FAILED RESOURCE_SETTING", "${status(task)} ${read(task).failureCause}")
    }

    @Test
    @DisplayName("고치려던 PR에 다른 commit이 더해졌으면 고치지 않는다고 한다")
    fun dropsMovedFix() {
        val task: TaskId = submit(1)
        runNextTask.execute()
        jdbcClient.sql("insert into task_fix (task_id, fix_number, kind, head_commit, failed_jobs, failure_log, created_at) values (?, 1, 'CI', 'c1', 'build', 'log', utc_timestamp(6))").param(task.value).update()
        jdbcClient.sql("update task set status = 'FAILED', failure_cause = 'AGENT', fix_number = 1").update()
        jdbcClient.sql("update pull_request set head_commit = 'c1'").update()
        assertEquals(RetryStart.ANEW, preview(task).start)
        jdbcClient.sql("update pull_request set head_commit = 'c2'").update()
        assertEquals(RetryStart.MOVED, preview(task).start)
        assertTrue("고치기를 그만둡니다." in shown(task).start)
        // 끝낸 결과가 남아 있으면 더해진 것이 그것을 push한 것일 수도 있다.
        jdbcClient.sql("update task_attempt set fix_number = 1").update()
        workspaceManager.remaining += task.value
        assertEquals(RetryStart.UNKNOWN, preview(task).start)
        jdbcClient.sql("update task_fix set kind = 'MERGE_REVIEW', reviewer = 'kotlin-backend', failed_jobs = null, failure_log = null").update()
        assertEquals(RetryStart.RESULT, preview(task).start)
    }

    @Test
    @DisplayName("agent가 물은 것을 묻기 전에 멈췄으면 답해야 한다고 하고, 다시 맡기면 agent를 실행하지 않고 묻는다")
    fun asksLeftQuestion() {
        val task: TaskId = submit(1)
        workspaceManager.push = { error("push하지 못했다") }
        runNextTask.execute()
        jdbcClient.sql("update task_attempt set final_response = ?").param("```ade-question\n{\"question\": \"지울까요?\", \"options\": [\"예\", \"아니요\"], \"recommended\": 1, \"reason\": \"까닭\"}\n```").update()
        assertEquals(RetryStart.QUESTION, preview(task).start)

        val ran: Int = agentRunner.ran.size
        retryTask.execute(task, viewer)
        runNextTask.execute()
        assertEquals("ASKED $ran", "${status(task)} ${agentRunner.ran.size}")
    }

    @Test
    @DisplayName("같은 이슈의 끝나지 않은 다른 일을 보여 준다. 같은 범위를 맡아 진행 중이면 다시 맡길 수 없다")
    fun showsOthers() {
        val task: TaskId = submit(1)
        cancelTask.execute(task, viewer)
        assertEquals(emptyList<String>(), shown(task).others.map { it.id })
        val replacing: TaskId = submit(1)
        assertEquals(listOf("${replacing.value} 같은 일을 하고 있어, 끝나기 전에는 다시 시도할 수 없습니다."), shown(task).others.map { "${it.id} ${it.note}" })
        assertThrows(AnotherTaskActiveException::class.java) { retryTask.execute(task, viewer) }

        runNextTask.execute()
        assertEquals("PR_OPENED", status(replacing))
        assertEquals(listOf("열려 있습니다."), shown(task).others.map { it.note })
        jdbcClient.sql("update pull_request set state = 'MERGED', ended_at = utc_timestamp(6)").update()
        assertEquals(listOf("이미 병합됐습니다."), shown(task).others.map { it.note })
        jdbcClient.sql("update pull_request set state = 'CLOSED', ended_at = utc_timestamp(6)").update()
        assertEquals(emptyList<String>(), shown(task).others.map { it.id })
    }

    @Test
    @DisplayName("기다리던 앞의 작업도 멈췄으면 끝난 뒤에 시작한다고 하지 않는다. 앞뒤가 돌고 돌아도 읽는다")
    fun readsStoppedPrior() {
        val prior: TaskId = submit(1)
        val task: TaskId = submit(2, after = prior)
        listOf(task, prior).forEach { cancelTask.execute(it, viewer) }
        assertEquals(listOf("앞의 작업(#1)도 멈춰 있어, 그 작업을 이어 가기 전에는 시작하지 않습니다."), shown(task).holds)

        val replacing: TaskId = submit(1)
        val waiting: TaskId = submit(3, after = replacing)
        cancelTask.execute(replacing, viewer)
        jdbcClient.sql("insert into task_prior (prior_id, task_id) values (?, ?)").params(task.value, prior.value).update()
        assertEquals(listOf(waiting), preview(prior).followers.map { it.task.id })
    }

    private fun preview(id: TaskId): RetryPreview = checkNotNull(getTask.execute(id, viewer).retry)

    // 화면에 쓰는 글.
    private fun shown(id: TaskId): RetryDetail = checkNotNull(RetryDetail.of(getTask.execute(id, viewer), site))

    private fun submit(issue: Int, after: TaskId? = null): TaskId =
        taskSubmitter.submit(TaskOrder(projectCatalog.getReady(project.ref), issue, null, null, "kotlin-backend", listOfNotNull(after), TaskKind.CHANGE, null)).task.id

    private fun answer(cost: String, outcome: AgentOutcome = AgentOutcome.SUCCEEDED) {
        agentRunner.behavior = {
            AgentResult(outcome, finalResponse = "고쳤다", failureReason = "실패했다".takeIf { outcome != AgentOutcome.SUCCEEDED }, usage = AgentUsage(listOf(ModelUsage("some-model", 1, 1, 0, 0, BigDecimal(cost))), complete = true))
        }
    }

    private fun move(goal: Goal, status: GoalStatus) {
        goalRepository.update(checkNotNull(goalRepository.find(goal.id)).copy(status = status, endedAt = Instant.now().takeIf { status.isEnded }))
    }

    // 실제로 기다리는 작업. 취소한 것은 뺀다.
    private fun waitingFor(id: TaskId): Set<TaskId> =
        jdbcClient.sql("select id from task where id in (select task_id from task_prior where prior_id = ?) and status = 'QUEUED'").param(id.value).query(String::class.java).list().filterNotNull().map { TaskId(it) }.toSet()

    private fun read(id: TaskId): Task = checkNotNull(taskRepository.find(id))

    private fun status(id: TaskId): String = read(id).status.name

    private fun assertAmount(expected: String, actual: BigDecimal) = assertEquals(0, BigDecimal(expected).compareTo(actual), "$expected != $actual")
}
