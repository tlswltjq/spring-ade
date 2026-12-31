package com.ade.application

import com.ade.FakeAgentContainers
import com.ade.FakeAgentRunner
import com.ade.FakeCheckRunner
import com.ade.FakeCiRuns
import com.ade.FakePullRequestComments
import com.ade.FakePullRequests
import com.ade.FakeWorkerConfiguration
import com.ade.FakeWorkspaceManager
import com.ade.MySqlTestConfiguration
import com.ade.TestGoals
import com.ade.TestLogin
import com.ade.TestProjects
import com.ade.WithoutSubscription
import com.ade.domain.AgentInterruptedException
import com.ade.domain.AgentJob
import com.ade.domain.AgentOutcome
import com.ade.domain.AgentResult
import com.ade.domain.AgentUsage
import com.ade.domain.AttemptRecord
import com.ade.domain.AutoMergePolicy
import com.ade.domain.AutoMergeState
import com.ade.domain.CheckResult
import com.ade.domain.ChangedFile
import com.ade.domain.CiStatus
import com.ade.domain.FailureCause
import com.ade.domain.GitHubUnavailableException
import com.ade.domain.Goal
import com.ade.domain.GoalAnswer
import com.ade.domain.GoalAsk
import com.ade.domain.GoalDesk
import com.ade.domain.GoalHold
import com.ade.domain.GoalNotRunnableException
import com.ade.domain.GoalOutcome
import com.ade.domain.GoalProgressReader
import com.ade.domain.GoalQuestions
import com.ade.domain.GoalReader
import com.ade.domain.GoalRound
import com.ade.domain.GoalSpending
import com.ade.domain.GoalStatus
import com.ade.domain.GoalStopper
import com.ade.domain.IssueAuthor
import com.ade.domain.MergeConflict
import com.ade.domain.MergeResult
import com.ade.domain.MergeScope
import com.ade.domain.MergeVerdict
import com.ade.domain.Mergeability
import com.ade.domain.ModelUsage
import com.ade.domain.Project
import com.ade.domain.ProjectBusyException
import com.ade.domain.ProjectCatalog
import com.ade.domain.ProjectState
import com.ade.domain.PullRequestSnapshot
import com.ade.domain.PullRequestState
import com.ade.domain.Remark
import com.ade.domain.ReviewMode
import com.ade.domain.SettingsRejectedException
import com.ade.domain.Task
import com.ade.domain.TaskId
import com.ade.domain.TaskKind
import com.ade.domain.TaskNotRetryableException
import com.ade.domain.TaskOrder
import com.ade.domain.TaskRetrier
import com.ade.domain.TaskSubmitter
import com.ade.domain.Viewer
import com.ade.storage.GoalRepository
import com.ade.storage.TaskRepository
import com.ade.testAgent
import com.ade.testAnalyst
import java.math.BigDecimal
import java.time.Instant
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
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
import org.junit.jupiter.api.extension.ExtendWith
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.transaction.support.TransactionTemplate

// Goal에 속한 작업을 언제 실행하고, 얼마까지 쓰고, 언제 병합하는지. agent와 GitHub는 가짜다.
@Tag("db")
@Import(MySqlTestConfiguration::class, FakeWorkerConfiguration::class, TestProjects::class, TestLogin::class, TestGoals::class)
@SpringBootTest(properties = ["ade.mode=app", "ade.app.operator-id=7", "ade.worker.enabled=true", "ade.worker.initial-delay=1h"])
class GoalTasksTest(
    @param:Autowired private val testProjects: TestProjects,
    @param:Autowired private val testGoals: TestGoals,
    @param:Autowired private val projectCatalog: ProjectCatalog,
    @param:Autowired private val goalRepository: GoalRepository,
    @param:Autowired private val taskRepository: TaskRepository,
    @param:Autowired private val goalDesk: GoalDesk,
    @param:Autowired private val goalStopper: GoalStopper,
    @param:Autowired private val goalQuestions: GoalQuestions,
    @param:Autowired private val goalProgressReader: GoalProgressReader,
    @param:Autowired private val goalSpending: GoalSpending,
    @param:Autowired private val goalReader: GoalReader,
    @param:Autowired private val taskSubmitter: TaskSubmitter,
    @param:Autowired private val taskRetrier: TaskRetrier,
    @param:Autowired private val registerAgent: RegisterAgent,
    @param:Autowired private val saveAutoMerge: SaveAutoMerge,
    @param:Autowired private val chooseReviewMode: ChooseReviewMode,
    @param:Autowired private val getAutoMerge: GetAutoMerge,
    @param:Autowired private val previewAutoMerge: PreviewAutoMerge,
    @param:Autowired private val getTask: GetTask,
    @param:Autowired private val retryTask: RetryTask,
    @param:Autowired private val cancelTask: CancelTask,
    @param:Autowired private val archiveProject: ArchiveProject,
    @param:Autowired private val runNextTask: RunNextTask,
    @param:Autowired private val trackPullRequests: TrackPullRequests,
    @param:Autowired private val sendReplies: SendReplies,
    @param:Autowired private val recoverInterruptedTasks: RecoverInterruptedTasks,
    @param:Autowired private val agentRunner: FakeAgentRunner,
    @param:Autowired private val containers: FakeAgentContainers,
    @param:Autowired private val checkRunner: FakeCheckRunner,
    @param:Autowired private val workspaceManager: FakeWorkspaceManager,
    @param:Autowired private val pullRequests: FakePullRequests,
    @param:Autowired private val ciRuns: FakeCiRuns,
    @param:Autowired private val comments: FakePullRequestComments,
    @param:Autowired private val transactionTemplate: TransactionTemplate,
    @param:Autowired private val jdbcClient: JdbcClient,
) {
    // 댓글로 시킬 수 있는 운영자다.
    private val viewer: Viewer = testProjects.viewer()
    private val project: Project by lazy { testProjects.create(viewer) }

    // PR의 번호마다 마지막 commit이 몇 번째인지와, 사람이 마지막으로 바꾼 때.
    private val versions: MutableMap<Int, Int> = mutableMapOf()
    private val changedAt: MutableMap<Int, Instant> = mutableMapOf()
    private val conflicted: MutableSet<Int> = mutableSetOf()

    // 충돌하는지 GitHub가 아직 계산하지 않은 PR.
    private val calculating: MutableSet<Int> = mutableSetOf()
    private val merged: MutableSet<Int> = mutableSetOf()
    private val opened = AtomicInteger()
    private val prompts: MutableList<String> = CopyOnWriteArrayList()

    // 시도마다 쓸 수 있던 금액.
    private val budgets: MutableList<String> = CopyOnWriteArrayList()

    @BeforeEach
    fun start() {
        clean()
        jdbcClient.sql("update project set state = 'ARCHIVED'").update()
        agentRunner.reset()
        checkRunner.reset()
        workspaceManager.reset()
        pullRequests.reset()
        ciRuns.reset()
        comments.reset()
        registerAgent.execute(testAgent())
        pullRequests.open = { "https://github.com/octo/sample/pull/${opened.incrementAndGet().also { versions[it] = 1 }}" }
        pullRequests.read = { snapshot(it) }
        pullRequests.merge = { merged += it; MergeResult.Merged(FakePullRequests.MERGE_COMMIT) }
        ciRuns.status = { CiStatus.PASSED }
        answer(cost = "0.1")
    }

    // 같은 DB를 쓰는 다른 테스트에 남기지 않는다.
    @AfterEach
    fun clean() {
        testGoals.clean()
        listOf(
            "restored_task", "restoration", "auto_merge", "project_auto_merge", "task_attempt_check", "task_attempt_usage", "task_attempt_quota", "task_attempt",
            "issue_request", "issue_watch", "reply", "pull_request", "task_fix", "task_prior", "task",
        ).forEach { jdbcClient.sql("delete from $it").update() }
    }

    @Test
    @DisplayName("나눈 이슈의 작업은 누가 맡겨도 Goal의 것이고, Goal이 멈추거나 상한에 닿으면 꺼내지 않는다. 다른 작업은 그대로 한다")
    fun claimsOnlyRunnable() {
        val goal: Goal = goalWithIssues(1)
        val task: TaskId = submit(1)
        assertEquals(goal.id, read(task).goalId)

        listOf(GoalStatus.LIMITED to GoalHold.LIMITED, GoalStatus.STOPPED to GoalHold.ENDED).forEach { (status, hold) ->
            move(goal, status)
            assertFalse(runNextTask.execute(), "$status")
            assertEquals("QUEUED", status(task))
            assertEquals(hold, getTask.execute(task, viewer).wait?.goal)
        }
        val other: TaskId = submit(50)
        assertNull(read(other).goalId)
        assertTrue(runNextTask.execute())
        assertEquals("PR_OPENED QUEUED", "${status(other)} ${status(task)}")

        // 사람에게 묻는 동안에도 이미 맡긴 것은 한다.
        move(goal, GoalStatus.ASKING)
        assertNull(getTask.execute(task, viewer).wait)
        runNextTask.execute()
        assertEquals("PR_OPENED", status(task))
    }

    @Test
    @DisplayName("꺼낼 것을 고른 뒤에 Goal을 멈췄으면 시작하지 않는다")
    fun rechecksWhenClaiming() {
        val goal: Goal = goalWithIssues(1)
        val task: TaskId = submit(1)
        val claimed: CompletableFuture<Boolean> = whileLocking(goal, GoalStatus.STOPPED) { runNextTask.execute() }

        assertFalse(claimed.get(10, TimeUnit.SECONDS))
        assertEquals("QUEUED", status(task))
        assertEquals(emptyList<String>(), agentRunner.ran)
    }

    @Test
    @DisplayName("끝나거나 멈춘 Goal의 이슈를 사람이 새로 맡기면 따로 맡긴 작업이다. Goal이 맡기는 것은 받지 않는다")
    fun submitsAfterEnd() {
        val goal: Goal = goalWithIssues(1, 2, 3)
        // 접수하는 사이에 멈춰도 같다.
        val racing: CompletableFuture<TaskId> = whileLocking(goal, GoalStatus.STOPPED) { submit(1) }
        assertNull(read(racing.get(10, TimeUnit.SECONDS)).goalId)
        val task: TaskId = submit(2)
        assertNull(read(task).goalId)
        assertThrows(GoalNotRunnableException::class.java) { submit(3, goal) }
        assertEquals(2, count("task"))
        repeat(2) { assertTrue(runNextTask.execute()) }

        // 상한에 닿은 것이면 받아 두고 기다린다.
        move(goal, GoalStatus.LIMITED)
        assertThrows(GoalNotRunnableException::class.java) { submit(3, goal) }
        assertEquals(goal.id, read(submit(3)).goalId)
        assertFalse(runNextTask.execute())
    }

    @Test
    @DisplayName("멈춘 Goal의 PR에는 서버가 스스로 고치기를 시작하지 않는다. 사람이 댓글로 시킨 것은 금액이 남지 않았어도 한다")
    fun runsHumanRequest() {
        val goal: Goal = goalWithIssues(1, budget = "1.05")
        val task: TaskId = open(1)
        assertTrue(goalSpending.isExhausted(goal))
        ciRuns.status = { CiStatus.FAILED }
        track(3)
        move(goal, GoalStatus.STOPPED)
        track(3)
        assertEquals("PR_OPENED 0", "${status(task)} ${count("task_fix")}")
        assertEquals(0, ciRuns.reads)

        comments.remarks += Remark("https://github.com/octo/x/pull/1#issuecomment-1", IssueAuthor("octo", "OWNER", OPERATOR), "/ade 이름을 바꿔 줘", Instant.now())
        changedAt[1] = Instant.now()
        jdbcClient.sql("update pull_request set comments_read_at = null").update()
        track()
        assertEquals("QUEUED", status(task))
        assertNull(getTask.execute(task, viewer).wait)
        budgets.clear()
        assertTrue(runNextTask.execute())
        // 사람이 새로 시킨 것이라 작업의 금액도 새로 센다.
        assertEquals("PR_OPENED 5", "${status(task)} ${budgets.single()}")
        assertEquals(listOf("REVIEW PUSHED"), rows("select concat(kind, ' ', result) from task_fix"))
        // 쓴 금액은 Goal의 것으로 센다.
        assertAmount("0.2", goalSpending.spentUsd(goal.id))
    }

    @Test
    @DisplayName("시도마다 작업과 Goal 가운데 적게 남은 만큼만 쓰게 한다. 얼마를 썼는지 모르면 쓸 수 있던 만큼 쓴 것으로 보고, 남지 않으면 실패로 끝내지 않고 기다린다")
    fun limitsByGoal() {
        val goal: Goal = goalWithIssues(1, 2, 3, budget = "8")
        answer(cost = "4.5")
        open(1)
        assertAmount("4.5", goalSpending.spentUsd(goal.id))

        // 얼마를 썼는지 알려 주지 않는다. 실행하는 동안에도 상한만큼 쓴 것으로 센다.
        var whileRunning = BigDecimal.ZERO
        answer(cost = null) { whileRunning = goalSpending.spentUsd(goal.id) }
        open(2)
        assertEquals(listOf("5", "3.5"), budgets)
        assertAmount("8", whileRunning)
        assertAmount("8", goalSpending.spentUsd(goal.id))

        val waiting: TaskId = submit(3)
        repeat(2) { assertFalse(runNextTask.execute()) }
        assertEquals("QUEUED LIMITED", "${status(waiting)} ${getTask.execute(waiting, viewer).wait?.goal}")
        // Goal이 아닌 작업은 앞의 것이 기다려도 한다.
        open(50)

        val extended: Goal = checkNotNull(goalRepository.find(goal.id)).let { it.copy(limits = it.limits.copy(budgetUsd = BigDecimal("16"))) }
        goalRepository.update(extended)
        // agent를 띄우지 못했으면 쓰지 않은 것이다.
        workspaceManager.onRemove = {}
        pullRequests.find = { error("읽지 못했다") }
        assertTrue(runNextTask.execute())
        assertEquals("FAILED PREPARATION", "${status(waiting)} ${read(waiting).failureCause}")
        assertAmount("8", goalSpending.spentUsd(goal.id))
        pullRequests.find = { null }
        assertNull(retryTask.execute(waiting, viewer).failureCause)

        // 사람이 다시 맡겨 작업의 금액을 새로 세도 Goal은 모두 센다.
        answer(cost = "1", outcome = AgentOutcome.FAILED)
        runNextTask.execute()
        assertEquals(FailureCause.AGENT, read(waiting).failureCause)
        retryTask.execute(waiting, viewer)
        assertAmount("9", goalSpending.spentUsd(goal.id))
    }

    @Test
    @ExtendWith(WithoutSubscription::class)
    @DisplayName("함께 시작한 두 시도가 Goal에 남은 금액을 저마다 다 쓰지 않는다. 도중에 끊긴 것은 상한만큼 쓴 것으로 센다")
    fun sharesRemaining() {
        val goal: Goal = goalWithIssues(1, 2, 3, budget = "7")
        (1..3).forEach { submit(it) }
        val running = CountDownLatch(2)
        val finish = CountDownLatch(1)
        answer(cost = "1") {
            running.countDown()
            finish.await(10, TimeUnit.SECONDS)
        }
        val workers: List<CompletableFuture<Boolean>> = (1..2).map { CompletableFuture.supplyAsync { runNextTask.execute() } }
        assertTrue(running.await(10, TimeUnit.SECONDS))
        assertEquals(listOf("2", "5"), budgets.sorted())
        assertAmount("7", goalSpending.spentUsd(goal.id))
        assertFalse(runNextTask.execute())
        finish.countDown()
        workers.forEach { assertTrue(it.get(10, TimeUnit.SECONDS)) }
        assertAmount("2", goalSpending.spentUsd(goal.id))

        jdbcClient.sql("update task_attempt set status = 'INTERRUPTED', usage_complete = null where limit_usd = 2").update()
        assertAmount("3", goalSpending.spentUsd(goal.id))
    }

    @Test
    @ExtendWith(WithoutSubscription::class)
    @DisplayName("서버가 멈추며 끊은 실행은 그때까지 쓴 만큼만 센다. 작업은 다시 켤 때 이어 간다")
    fun countsInterruptedByUsage() {
        val goal: Goal = goalWithIssues(1, budget = "7")
        val task: TaskId = submit(1)
        val usage = AgentUsage(listOf(ModelUsage("some-model", 1, 1, 0, 0, BigDecimal("0.25"))), complete = true)
        agentRunner.behavior = { throw AgentInterruptedException(AgentResult(AgentOutcome.INTERRUPTED, failureReason = AgentResult.SERVER_STOPPED, usage = usage)) }
        assertThrows(InterruptedException::class.java) { runNextTask.execute() }

        val interrupted: AttemptRecord = getTask.execute(task, viewer).history.attempts.single()
        assertEquals("RUNNING INTERRUPTED 실행 중에 서버가 멈췄습니다.", "${status(task)} ${interrupted.status} ${interrupted.failureReason}")
        assertAmount("0.25", goalSpending.spentUsd(goal.id))
        // 자원의 예산에서도 예약한 만큼이 아니라 쓴 만큼 뺀다.
        assertAmount("0.25", jdbcClient.sql("select charged_usd from task_attempt").query(BigDecimal::class.java).single())

        assertEquals(1, recoverInterruptedTasks.execute().resumed)
        assertAmount("0.25", goalSpending.spentUsd(goal.id))
        answer(cost = "1")
        runNextTask.execute()
        assertEquals("PR_OPENED", status(task))
        assertAmount("1.25", goalSpending.spentUsd(goal.id))
    }

    @Test
    @ExtendWith(WithoutSubscription::class)
    @DisplayName("agent를 띄우기 전에 서버가 멈췄으면 쓴 것이 없다")
    fun countsNothingBeforeStart() {
        val goal: Goal = goalWithIssues(1, budget = "7")
        val task: TaskId = submit(1)
        containers.onPrepare = { throw InterruptedException() }
        try {
            assertThrows(InterruptedException::class.java) { runNextTask.execute() }
        } finally {
            containers.onPrepare = {}
        }
        assertTrue(prompts.isEmpty())
        assertEquals(1, recoverInterruptedTasks.execute().resumed)
        assertAmount("0", goalSpending.spentUsd(goal.id))
        assertAmount("0", jdbcClient.sql("select charged_usd from task_attempt").query(BigDecimal::class.java).single())
        answer(cost = "1")
        runNextTask.execute()
        assertEquals("PR_OPENED", status(task))
        assertAmount("1", goalSpending.spentUsd(goal.id))
    }

    @Test
    @DisplayName("Goal의 PR만 병합하는 프로젝트에서 나머지 PR은 리뷰해 판정만 한다")
    fun mergesOnlyGoalPullRequests() {
        goalWithIssues(1)
        turnOn()
        val other: TaskId = open(50)
        val task: TaskId = open(1)
        track(2)
        assertEquals("QUEUED QUEUED", "${status(other)} ${status(task)}")
        repeat(2) { runNextTask.execute() }
        track(3)
        assertEquals(listOf("2 ${commit(2)}"), pullRequests.merged)
        assertTrue(autoMerge(other).startsWith("HELD 병합 가능하다고 판정했습니다. 이 프로젝트에서는 목표로 생성한 PR만 자동 병합하므로"), autoMerge(other))

        // 규칙의 다른 것을 고치거나 껐다 켜도 Goal의 PR만 병합한다. 켜면 병합된다고 미리 보여 주는 것도 같다.
        fun policy(): AutoMergePolicy = getAutoMerge.execute(viewer, project.id)
        assertTrue(saveAutoMerge.execute(viewer, project.id, policy().copy(maxLines = 200)).goalOnly)
        assertEquals(listOf(other), previewAutoMerge.execute(viewer, project.id).map { it.task.id })
        assertTrue(chooseReviewMode.execute(viewer, project.id, ReviewMode.OFF).goalOnly)
        assertEquals(emptyList<TaskId>(), previewAutoMerge.execute(viewer, project.id).map { it.task.id })
        assertTrue(saveAutoMerge.execute(viewer, project.id, policy().copy(mode = ReviewMode.MERGE)).goalOnly)
        track(2)
        assertTrue(autoMerge(other).startsWith("HELD 병합 가능하다고 판정했습니다. 이 프로젝트에서는 목표로 생성한 PR만 자동 병합하므로"), autoMerge(other))

        // 사람이 모든 PR로 바꿨다. 이미 통과한 리뷰를 다시 하지 않는다.
        assertFalse(saveAutoMerge.execute(viewer, project.id, policy().copy(goalOnly = false)).goalOnly)
        track(2)
        assertEquals("MERGED", autoMerge(other).substringBefore(' '))

        // 병합하려던 중에 되돌리면 사람에게 넘긴다.
        val last: TaskId = open(51)
        track()
        assertEquals("QUEUED", status(last))
        saveAutoMerge.execute(viewer, project.id, policy().copy(goalOnly = true))
        runNextTask.execute()
        track()
        assertTrue(autoMerge(last).startsWith("HELD 병합 가능하다고 판정했습니다. 이 프로젝트에서는 목표로 생성한 PR만 자동 병합하므로"), autoMerge(last))
        assertEquals(2, pullRequests.merged.size)
    }

    @Test
    @DisplayName("병합을 시키고 답을 받지 못한 PR이 있을 때 Goal의 PR만으로 바꾸면, 잠시 병합되기를 기다렸다가 사람에게 넘긴다. Goal의 PR이 끝없이 기다리지 않는다")
    fun yieldsUnknownMergeToGoals() {
        goalWithIssues(1)
        turnOn()
        fun setGoalOnly(goalOnly: Boolean) = saveAutoMerge.execute(viewer, project.id, getAutoMerge.execute(viewer, project.id).copy(goalOnly = goalOnly))
        setGoalOnly(false)
        val merge: (Int) -> MergeResult = pullRequests.merge
        fun openWithoutAnswer(issue: Int): TaskId = open(issue).also {
            track()
            runNextTask.execute()
            pullRequests.merge = { throw GitHubUnavailableException("끊겼다") }
            track()
            assertEquals("MERGING 병합하고 있습니다.", autoMerge(it))
        }
        val merged: TaskId = openWithoutAnswer(50)
        setGoalOnly(true)
        // 시킨 병합은 늦게 끝날 수 있다. 끝나면 서버가 한 것으로 적어 그 뒤의 CI를 본다.
        track()
        assertEquals("MERGING 병합하고 있습니다.", autoMerge(merged))
        merge(1)
        track()
        assertEquals("MERGED", autoMerge(merged).substringBefore(' '))

        setGoalOnly(false)
        pullRequests.merge = merge
        val stuck: TaskId = openWithoutAnswer(51)
        setGoalOnly(true)
        pullRequests.merge = merge
        jdbcClient.sql("update auto_merge set updated_at = updated_at - interval 6 minute where task_id = ?").param(stuck.value).update()
        track()
        assertTrue(autoMerge(stuck).startsWith("HELD 병합 가능하다고 판정했습니다. 이 프로젝트에서는 목표로 생성한 PR만 자동 병합하므로"), autoMerge(stuck))
        val task: TaskId = open(1)
        track()
        runNextTask.execute()
        track(2)
        assertEquals("MERGED", autoMerge(task).substringBefore(' '))
    }

    @Test
    @DisplayName("병합을 시키고 답을 받지 못한 사이에 Goal을 멈춰도, 늦게 병합되면 서버가 한 것으로 적는다")
    fun recordsLateMergeOfStopped() {
        val goal: Goal = goalWithIssues(1)
        turnOn()
        val merge: (Int) -> MergeResult = pullRequests.merge
        val task: TaskId = open(1)
        track()
        runNextTask.execute()
        pullRequests.merge = { throw GitHubUnavailableException("끊겼다") }
        track()
        move(goal, GoalStatus.STOPPED)
        track(2)
        assertEquals("MERGING 병합하고 있습니다.", autoMerge(task))
        merge(1)
        track()
        assertEquals("MERGED WATCHING", rows("select concat(status, ' ', after_status) from auto_merge").single())
    }

    @Test
    @DisplayName("리뷰를 통과한 뒤나 병합하기 바로 앞에서 Goal을 멈춰도 병합하지 않는다. 상한에 닿은 것은 계속하면 병합한다")
    fun neverMergesStopped() {
        val goal: Goal = goalWithIssues(1)
        turnOn()
        val task: TaskId = open(1)
        track()
        runNextTask.execute()
        assertEquals("APPROVED", rows("select result from task_fix").single())

        move(goal, GoalStatus.LIMITED)
        track(2)
        assertTrue(autoMerge(task).startsWith("WAITING 이 PR이 속한 목표가 상한에"), autoMerge(task))

        move(goal, GoalStatus.ACTIVE)
        // 규칙을 다 본 뒤, 병합을 시키기 바로 앞이다.
        pullRequests.behind = { 0.also { move(goal, GoalStatus.STOPPED) } }
        trackPullRequests.execute()
        assertEquals(emptyList<String>(), pullRequests.merged)
        track(3)
        sendReplies.execute()
        assertEquals("HELD 이 PR이 속한 목표가 완료되거나 중단됐습니다.", autoMerge(task))
        assertEquals(1, comments.written.count { "목표가 완료되거나 중단됐습니다" in it })
        assertEquals(emptyList<String>(), pullRequests.merged)

        pullRequests.behind = { 0 }
        move(goal, GoalStatus.ACTIVE)
        changedAt[1] = Instant.now()
        track()
        assertEquals(1, pullRequests.merged.size)
    }

    @Test
    @DisplayName("상한에 닿거나 멈춘 Goal의 PR은 병합할 자리를 쥐고 있지 않는다")
    fun releasesSlot() {
        val goal: Goal = goalWithIssues(1)
        saveAutoMerge.execute(viewer, project.id, AutoMergePolicy.DEFAULT.copy(mode = ReviewMode.MERGE, scope = MergeScope.SMALL_CHANGES))
        val task: TaskId = open(1)
        val other: TaskId = open(50)
        track()
        assertEquals("QUEUED PR_OPENED", "${status(task)} ${status(other)}")
        assertEquals("WAITING 먼저 병합할 PR을 기다립니다.", autoMerge(other))

        move(goal, GoalStatus.LIMITED)
        track()
        assertEquals("QUEUED QUEUED", "${status(task)} ${status(other)}")
        runNextTask.execute()
        track()
        assertEquals(listOf("2 ${commit(2)}"), pullRequests.merged)
    }

    @Test
    @DisplayName("리뷰하다 멈춘 작업을 다시 맡겨 Goal에서 빠졌으면 사람에게 넘긴다. 다음 Goal의 PR이 병합될 자리를 쥐고 있지 않는다")
    fun releasesSlotOfLeft() {
        val goal: Goal = goalWithIssues(1)
        turnOn()
        val left: TaskId = open(1)
        track()
        goalStopper.stop(goal.id)
        assertEquals("CANCELED", status(left))
        retryTask.execute(left, viewer)
        assertTrue(runNextTask.execute())
        assertEquals("PR_OPENED null", "${status(left)} ${read(left).goalId}")

        testGoals.addIssue(testGoals.create(viewer, project, issueNumber = 200, round = 1), number = 1, issueNumber = 2)
        val next: TaskId = open(2)
        repeat(3) { track(); runNextTask.execute() }
        assertEquals(listOf("2 ${commit(2)}"), pullRequests.merged, autoMerge(next))
        assertTrue(autoMerge(left).startsWith("HELD "), autoMerge(left))
        sendReplies.execute()
        assertEquals(1, comments.written.count { "목표로 생성한 PR만 자동 병합하므로" in it })
    }

    @Test
    @DisplayName("Goal의 PR이 충돌하면 commit마다 한 번, max-fixes까지 스스로 푼다. 다른 PR의 충돌은 사람을 기다린다")
    fun resolvesConflicts() {
        val goal: Goal = goalWithIssues(1)
        val other: TaskId = open(50)
        val task: TaskId = open(1)
        conflicted += setOf(1, 2)
        workspaceManager.conflict = MergeConflict("CONFLICT (content): Merge conflict in README.md", emptyList())
        prompts.clear()
        // 고쳤지만 GitHub가 아직 앞의 commit을 준다. 같은 commit에서 다시 하지 않는다.
        repeat(3) { track(); runNextTask.execute() }
        assertEquals("PR_OPENED PR_OPENED", "${status(other)} ${status(task)}")
        assertEquals(listOf("CONFLICT ${commit(2)} PUSHED"), fixes(task))
        assertTrue("# 할 일: 기준 branch와의 충돌 풀기" in prompts.single() && "이것만 한다" in prompts.single() && "/ade" !in prompts.single(), prompts.single())

        // 다른 PR이 병합돼 또 충돌했다. 두 번까지만 한다.
        repeat(3) {
            push(2)
            track()
            runNextTask.execute()
        }
        assertEquals(2, fixes(task).size)
        // 푼 것은 commit에 있다. 충돌을 풀었어도 CI를 고칠 횟수는 줄지 않는다.
        sendReplies.execute()
        assertEquals(emptyList<String>(), comments.written.toList())
        conflicted.clear()
        ciRuns.status = { CiStatus.FAILED }
        repeat(3) {
            push(2)
            track()
            runNextTask.execute()
        }
        assertEquals(listOf("CI", "CI"), fixes(task).drop(2).map { it.substringBefore(' ') })

        // 멈춘 Goal이면 풀지 않는다.
        jdbcClient.sql("delete from task_fix where kind = 'CONFLICT' and fix_number > 0").update()
        move(goal, GoalStatus.STOPPED)
        conflicted += 2
        push(2)
        track(2)
        assertEquals("PR_OPENED 2", "${status(task)} ${fixes(task).size}")
    }

    @Test
    @DisplayName("서버가 충돌을 풀어 commit이 바뀌어도 끝내지 못한 리뷰를 이어 센다. 거듭 실패한 PR이 한 번 통과했다고 병합하지 않는다")
    fun countsUnfinishedReviewsAcrossConflicts() {
        goalWithIssues(1)
        turnOn()
        val task: TaskId = open(1)
        track()
        failReview()
        // 한 번 실패한 뒤에 푼 commit이면 한 번 더 리뷰하고, 앞에서 실패한 것을 알린다.
        resolveConflict(1)
        track(2)
        checkRunner.behavior = { CheckResult(passed = false, reason = "exit 1", output = "SecondTest FAILED") }
        assertEquals("QUEUED", status(task))
        runNextTask.execute()
        track(2)
        assertEquals("HELD 병합 전 리뷰를 완료하지 못했습니다.", autoMerge(task))

        resolveConflict(1)
        track(3)
        assertEquals("PR_OPENED HELD 병합 전 리뷰를 완료하지 못했습니다.", "${status(task)} ${autoMerge(task)}")
        assertEquals(emptyList<String>(), pullRequests.merged)
    }

    @Test
    @DisplayName("취소한 리뷰를 다시 시도해 통과했으면, 자동 병합이 다시 보기 전에 목표가 보아도 멈춘 것으로 치지 않는다")
    fun forgetsHoldAfterRetry() {
        val goal: Goal = goalWithIssues(1)
        turnOn()
        val task: TaskId = open(1)
        track()
        cancelTask.execute(task, viewer)
        track(2)
        assertTrue(autoMerge(task).startsWith("HELD 이 PR의 마지막 작업을 취소했습니다."), autoMerge(task))
        retryTask.execute(task, viewer)
        review("무엇을 바꿨다.", "GRADE: T2\nVERDICT: MERGE")
        assertEquals("PR_OPENED RUNNING", "${status(task)} ${progress(goal)}")
        track(2)
        assertEquals("MERGED", autoMerge(task).substringBefore(' '))
    }

    @Test
    @DisplayName("목표의 PR도 등급이 높으면 사람에게 넘긴다. 사람이 병합하면 목표가 이어 간다")
    fun holdsHighGradesOfGoal() {
        val goal: Goal = goalWithIssues(1)
        turnOn()
        val task: TaskId = open(1)
        track()
        review("새 구조가 생긴다.", "GRADE: T4\nVERDICT: MERGE")
        track()
        assertTrue(autoMerge(task).startsWith("HELD 등급이 T4(새로운 개념 도입)입니다."), autoMerge(task))
        assertEquals("PERSON", progress(goal))
        assertEquals(listOf("T4 ESCALATED"), rows("select concat(grade, ' ', result) from task_fix"))
        assertEquals(emptyList<String>(), pullRequests.merged)
    }

    @Test
    @DisplayName("앞의 리뷰가 사람에게 넘긴 PR은, 충돌을 푼 뒤의 리뷰가 고칠 것만 있다고 해도 스스로 고치지 않고 넘긴다")
    fun leavesHeldAcrossConflicts() {
        goalWithIssues(1)
        turnOn()
        val task: TaskId = open(1)
        track()
        review("남의 주문이 보인다.", MergeVerdict.HELD)
        track()
        resolveConflict(1)
        track(2)
        review("1. 테스트가 없다.", MergeVerdict.RETURNED)
        assertTrue("# 앞의 리뷰가 넘긴 이유" in prompts.last() && "남의 주문이 보인다." in prompts.last(), prompts.last())
        // 묻기만 한 것은 사람이 다르게 정한 것이 아니다.
        jdbcClient.sql("update task_fix set kind = 'REVIEW', result = 'NO_CHANGES', request_url = 'https://github.com/octo/x/pull/1#issuecomment-1', request_author = 'octo', request_remarks = '[]', request_text = '왜?' where kind = 'CONFLICT'").update()
        track(3)
        assertEquals("PR_OPENED", status(task))
        assertTrue("이전 리뷰에서 담당자 확인을 요청한 PR이라 자동으로 수정하지 않습니다." in autoMerge(task), autoMerge(task))
    }

    @Test
    @DisplayName("리뷰가 고칠 것을 적은 뒤 고치기 전에 충돌하면, 충돌을 풀고 다시 리뷰할 때 앞에서 지적한 것을 알린다. 멈춘 목표의 PR은 고치지 않는다")
    fun tellsFindingsAcrossConflicts() {
        val goal: Goal = goalWithIssues(1)
        turnOn()
        val task: TaskId = open(1)
        track()
        review("1. 두 번 뺀다.", MergeVerdict.RETURNED)
        resolveConflict(1)
        track(2)
        review("1. 아직 두 번 뺀다.", MergeVerdict.RETURNED)
        assertTrue("# 앞의 리뷰가 지적한 것" in prompts.last() && "1. 두 번 뺀다." in prompts.last() && "고친 commit은 없다" in prompts.last(), prompts.last())

        move(goal, GoalStatus.STOPPED)
        track(3)
        assertEquals("PR_OPENED", status(task))
        assertEquals(listOf("MERGE_REVIEW", "CONFLICT", "MERGE_REVIEW"), fixes(task).map { it.substringBefore(' ') })
        move(goal, GoalStatus.ACTIVE)
        changedAt[1] = Instant.now().plusSeconds(1)
        track(2)
        assertEquals("QUEUED", status(task))
        assertEquals("FINDINGS", fixes(task).last().substringBefore(' '))
    }

    @Test
    @DisplayName("충돌을 푼 commit을 리뷰할 때 앞의 commit에서 실패한 검증과 리뷰어가 넘긴 이유를 알린다. 무엇이 바뀐 commit인지 사실대로 적는다")
    fun tellsEarlierReviewsAcrossConflicts() {
        goalWithIssues(1)
        turnOn()
        val task: TaskId = open(1)
        track()
        failReview()
        resolveConflict(1)
        track(2)
        review("돈을 두 번 뺀다.", MergeVerdict.HELD)
        assertTrue("LoginTest FAILED" in prompts.last() && "기준 branch와의 충돌을 푼 지금의 commit" in prompts.last() && "PR이 바꾼 코드는 같다" !in prompts.last(), prompts.last())
        assertFalse("# 앞의 리뷰가 넘긴 이유" in prompts.last(), prompts.last())
        track()
        assertTrue(autoMerge(task).startsWith("HELD 리뷰한 에이전트"), autoMerge(task))

        resolveConflict(1)
        track(2)
        review("한 번만 뺀다.", "GRADE: T1\n${MergeVerdict.APPROVED}")
        assertTrue("# 앞의 리뷰가 넘긴 이유" in prompts.last() && "돈을 두 번 뺀다." in prompts.last(), prompts.last())
        track()
        assertEquals("MERGED", autoMerge(task).substringBefore(' '))
    }

    @Test
    @DisplayName("다른 PR이 병합되려는 동안에는 충돌을 풀지 않고 기다린다. 풀기 시작하면 병합할 때까지 다른 PR이 끼어들지 않는다")
    fun resolvesConflictInTurn() {
        (1..3).forEach { goalWithIssues(it) }
        turnOn()
        val tasks: List<TaskId> = (1..2).map { open(it) }
        // 첫째가 먼저 병합하려고 리뷰를 기다린다. 처음 보는 PR의 차례는 정해져 있지 않다.
        jdbcClient.sql("update pull_request set checked_at = now(6) where pr_number = 2").update()
        track(2)
        conflicted += 2
        workspaceManager.conflict = MergeConflict("CONFLICT (content): Merge conflict in README.md", emptyList())
        track(2)
        assertEquals("QUEUED PR_OPENED", tasks.joinToString(" ") { status(it) })
        assertEquals("WAITING 선행 PR이 병합되면 충돌을 해결합니다.", autoMerge(tasks[1]))
        assertEquals(emptyList<String>(), fixes(tasks[1]))
        // 오래 기다려도 GitHub에서 읽지 못한 PR로 보지 않는다.
        jdbcClient.sql("update auto_merge set updated_at = updated_at - interval 2 hour").update()
        track()
        assertTrue(checkNotNull(getTask.execute(tasks[1], viewer).autoMerge).updatedAt.isAfter(Instant.now().minusSeconds(60)))
        // 앞의 PR이 병합되면 GitHub가 다시 계산한다. 그동안 사람에게 넘기지 않는다.
        calculating += 2
        runNextTask.execute()
        track(2)
        assertEquals(listOf("1 ${commit(1)}"), pullRequests.merged)
        assertEquals("WAITING 선행 PR이 병합되면 충돌을 해결합니다.", autoMerge(tasks[1]))
        calculating.clear()

        track()
        assertEquals("ACTIVE 기준 브랜치와의 충돌을 해결하고 있습니다.", autoMerge(tasks[1]))
        assertEquals("QUEUED", status(tasks[1]))
        // 푸는 사이에 연 PR은 충돌하지 않아도 기다린다.
        val third: TaskId = submit(3)
        repeat(2) { runNextTask.execute() }
        assertEquals("PR_OPENED PR_OPENED", "${status(tasks[1])} ${status(third)}")
        push(2)
        conflicted.clear()
        workspaceManager.conflict = null
        repeat(3) {
            track(2)
            runNextTask.execute()
        }
        track(2)
        assertEquals(listOf("1", "2", "3"), pullRequests.merged.map { it.substringBefore(' ') })
        sendReplies.execute()
        assertEquals(emptyList<String>(), comments.written.filter { "충돌합니다" in it })
    }

    @Test
    @DisplayName("기준 branch를 합치다 충돌을 먼저 알게 된 Goal의 PR은 사람에게 넘긴다고 하지 않고, GitHub가 충돌을 적으면 푼다")
    fun resolvesConflictFoundWhileUpdating() {
        goalWithIssues(1)
        turnOn()
        val task: TaskId = open(1)
        pullRequests.behind = { 1 }
        pullRequests.refuseUpdate = "merge conflict between base and head"
        track(2)
        assertTrue(autoMerge(task).startsWith("ACTIVE 기준 브랜치와 충돌합니다."), autoMerge(task))

        conflicted += 1
        workspaceManager.conflict = MergeConflict("CONFLICT (content): Merge conflict in README.md", emptyList())
        track()
        assertEquals("ACTIVE 기준 브랜치와의 충돌을 해결하고 있습니다.", autoMerge(task))
        runNextTask.execute()
        assertEquals(listOf("CONFLICT ${commit(1)} PUSHED"), fixes(task))
        sendReplies.execute()
        assertEquals(emptyList<String>(), comments.written.toList())
    }

    @Test
    @DisplayName("충돌을 막 풀었는데 읽어 둔 PR이 그전의 것이면 사람에게 넘기지 않고 다시 읽는다. 끝내 그대로면 넘긴다")
    fun waitsForPushedCommit() {
        goalWithIssues(1)
        turnOn()
        val task: TaskId = open(1)
        conflicted += 1
        workspaceManager.conflict = MergeConflict("CONFLICT (content): Merge conflict in README.md", emptyList())
        track()
        assertEquals("QUEUED", status(task))
        // 앞의 commit을 읽은 뒤에 다 풀었다.
        pullRequests.read = { number -> snapshot(number).also { if (status(task) == "QUEUED") runNextTask.execute() } }
        trackPullRequests.execute()
        assertEquals(listOf("CONFLICT ${commit(1)} PUSHED"), fixes(task))
        assertEquals("PR_OPENED ACTIVE 기준 브랜치와의 충돌을 해결하고 있습니다.", "${status(task)} ${autoMerge(task)}")
        // GitHub의 답이 늦어도 같다.
        track(2)
        assertEquals("ACTIVE 기준 브랜치와의 충돌을 해결하고 있습니다.", autoMerge(task))
        // 옛 commit의 실패한 CI를 고치지도 않는다.
        ciRuns.status = { CiStatus.FAILED }
        track(3)
        assertEquals(listOf("CONFLICT ${commit(1)} PUSHED"), fixes(task))
        ciRuns.status = { CiStatus.PASSED }
        sendReplies.execute()
        assertEquals(emptyList<String>(), comments.written.toList())

        jdbcClient.sql("update task_fix set finished_at = finished_at - interval 1 hour").update()
        track()
        assertEquals("HELD ${AutoMergeState.CONFLICTED}", autoMerge(task))
    }

    @Test
    @DisplayName("PR을 읽는 사이에 충돌이 없어져 풀기를 그만뒀으면, 읽어 둔 충돌을 보고 사람에게 넘기지 않는다")
    fun waitsAfterDroppedFix() {
        goalWithIssues(1)
        turnOn()
        val task: TaskId = open(1)
        conflicted += 1
        track()
        assertEquals("QUEUED", status(task))
        pullRequests.read = { number -> snapshot(number).also { if (status(task) == "QUEUED") runNextTask.execute() } }
        trackPullRequests.execute()
        assertEquals(listOf("CONFLICT ${commit(1)} DROPPED"), fixes(task))
        assertEquals("PR_OPENED ACTIVE 기준 브랜치와의 충돌을 해결하고 있습니다.", "${status(task)} ${autoMerge(task)}")
        sendReplies.execute()
        assertEquals(emptyList<String>(), comments.written.toList())
    }

    @Test
    @DisplayName("사람에게 넘긴 PR을 사람이 시켜 고쳤으면, 새 commit을 다시 보기 전까지 앞에서 넘긴 까닭으로 Goal이 묻지 않는다")
    fun forgetsHeldAfterFix() {
        val goal: Goal = goalWithIssues(1)
        turnOn()
        ciRuns.status = { CiStatus.STOPPED }
        val task: TaskId = open(1)
        track(2)
        assertTrue(autoMerge(task).startsWith("HELD CI가 취소됐거나"), autoMerge(task))
        assertEquals("PERSON", progress(goal))
        // 넘긴 지 오래됐어도 방금 고친 것은 오래 멈춘 것이 아니다.
        jdbcClient.sql("update auto_merge set head_since = head_since - interval 5 hour").update()

        comments.remarks += Remark("https://github.com/octo/x/pull/1#issuecomment-1", IssueAuthor("octo", "OWNER", OPERATOR), "/ade 다시 해 줘", Instant.now())
        changedAt[1] = Instant.now()
        track()
        assertEquals("QUEUED RUNNING", "${status(task)} ${progress(goal)}")
        runNextTask.execute()
        assertEquals(listOf("REVIEW ${commit(1)} PUSHED"), fixes(task))
        assertTrue(autoMerge(task).startsWith("HELD "), autoMerge(task))
        assertEquals("PR_OPENED RUNNING", "${status(task)} ${progress(goal)}")

        // 새 commit도 넘겼으면 묻는다.
        push(1)
        track(2)
        assertTrue(autoMerge(task).startsWith("HELD CI가 취소됐거나"), autoMerge(task))
        assertEquals("PERSON", progress(goal))
    }

    @Test
    @DisplayName("CI가 멈춘 PR의 충돌도 하나씩 푼다. 사람에게 넘긴 PR은 기다리는 동안에도 그대로 두고, 멈춘 Goal의 PR은 기다리지 않고 넘긴다")
    fun keepsHeldWhileWaiting() {
        val goals: List<Goal> = (1..3).map { goalWithIssues(it) }
        turnOn()
        ciRuns.status = { CiStatus.STOPPED }
        val tasks: List<TaskId> = (1..3).map { open(it) }
        track(2)
        assertTrue(tasks.all { autoMerge(it).startsWith("HELD CI가 취소됐거나") })
        move(goals[2], GoalStatus.STOPPED)
        changedAt[3] = Instant.now()
        conflicted += setOf(1, 2, 3)
        workspaceManager.conflict = MergeConflict("CONFLICT (content): Merge conflict in README.md", emptyList())
        track(2)
        val (resolving: List<TaskId>, waiting: List<TaskId>) = tasks.take(2).partition { status(it) == "QUEUED" }
        assertEquals("ACTIVE 기준 브랜치와의 충돌을 해결하고 있습니다.", autoMerge(resolving.single()))
        assertTrue(autoMerge(waiting.single()).startsWith("HELD CI가 취소됐거나"), autoMerge(waiting.single()))
        assertEquals("HELD 이 PR이 속한 목표가 완료되거나 중단됐습니다.", autoMerge(tasks[2]))
        // 그사이 새 commit이 더해졌으면 앞의 commit을 보고 넘긴 까닭은 지운다.
        push(tasks.indexOf(waiting.single()) + 1)
        track()
        assertEquals("WAITING 선행 PR이 병합되면 충돌을 해결합니다.", autoMerge(waiting.single()))
    }

    @Test
    @DisplayName("병합할 차례를 잡은 PR이 충돌했는데 Goal에 금액이 남지 않았으면, 사람에게 넘기지 않고 차례를 다른 Goal의 PR에 내준다")
    fun yieldsTurnWithoutMoney() {
        val spent: Goal = goalWithIssues(1, budget = "2.2")
        goalWithIssues(2)
        turnOn()
        val waiting: TaskId = open(1)
        // 리뷰로 남은 금액을 다 쓰고, 기준 branch를 합치는 사이에 충돌했다.
        answer(cost = "1.2")
        track()
        pullRequests.behind = { 1 }
        runNextTask.execute()
        track()
        assertTrue(goalSpending.isExhausted(spent))
        assertTrue(autoMerge(waiting).startsWith("ACTIVE "), autoMerge(waiting))
        pullRequests.behind = { 0 }
        answer(cost = "0.1")
        open(2)
        conflicted += 1
        repeat(3) {
            track()
            runNextTask.execute()
        }
        assertEquals(listOf("2"), pullRequests.merged.map { it.substringBefore(' ') })
        assertEquals("WAITING 이 PR이 속한 목표의 남은 예산이 부족해 리뷰할 수 없습니다.", autoMerge(waiting))
    }

    @Test
    @DisplayName("풀려고 보니 충돌이 없어졌으면 agent를 실행하지 않고 그만둔다")
    fun dropsVanishedConflict() {
        val goal: Goal = goalWithIssues(1)
        val task: TaskId = open(1)
        conflicted += 1
        track()
        runNextTask.execute()
        assertEquals(1, agentRunner.ran.size)
        assertEquals("PR_OPENED", status(task))
        assertEquals(listOf("CONFLICT ${commit(1)} DROPPED"), fixes(task))
        assertAmount("0.1", goalSpending.spentUsd(goal.id))
    }

    @Test
    @DisplayName("지시를 적는 화면은 자동 병합을 켰을 때만, 어디까지 스스로 병합하는지 말한다")
    fun foretellsScope() {
        fun expect(scope: MergeScope?) = assertEquals(scope, goalReader.readBoard(project).merging)
        expect(null)
        saveAutoMerge.execute(viewer, project.id, AutoMergePolicy.DEFAULT.copy(mode = ReviewMode.MERGE))
        expect(MergeScope.DOCUMENTS)
        saveAutoMerge.execute(viewer, project.id, getAutoMerge.execute(viewer, project.id).copy(scope = MergeScope.SMALL_CHANGES))
        expect(MergeScope.SMALL_CHANGES)
        jdbcClient.sql("update project_auto_merge set mode = 'REVIEW', halted_reason = 'CI가 실패했다'").update()
        expect(null)
    }

    @Test
    @DisplayName("리뷰할 에이전트의 이름을 분석용 에이전트가 쓰고 있으면 자동 병합을 켤 수 없다")
    fun refusesTakenReviewerName() {
        val reviewer = "merge-reviewer"
        // 다른 테스트는 같은 이름으로 리뷰할 에이전트를 등록한다.
        fun forgetReviewer() = listOf("agent_version where agent_name", "agent where name").forEach { jdbcClient.sql("delete from $it = '$reviewer'").update() }
        forgetReviewer()
        try {
            registerAgent.execute(testAnalyst(name = reviewer))
            val rejected: SettingsRejectedException = assertThrows(SettingsRejectedException::class.java) { saveAutoMerge.execute(viewer, project.id, AutoMergePolicy.DEFAULT.copy(mode = ReviewMode.MERGE)) }
            assertTrue(reviewer in rejected.reason, rejected.reason)
        } finally {
            forgetReviewer()
        }
    }

    @Test
    @DisplayName("끝내지 못한 리뷰를 다시 하기를 기다리는 동안에는 Goal이 사람에게 묻지 않는다. 다시 해도 끝내지 못하면 묻는다")
    fun waitsForReviewAgain() {
        val goal: Goal = goalWithIssues(1)
        turnOn()
        val task: TaskId = open(1)
        track()
        checkRunner.behavior = { CheckResult(passed = false, reason = "exit 1", output = "FAILED") }
        // 앞의 PR을 오래 기다리다 이제 리뷰했다.
        jdbcClient.sql("update auto_merge set head_since = head_since - interval 5 hour").update()
        runNextTask.execute()
        track()
        assertEquals("PR_OPENED RUNNING", "${status(task)} ${progress(goal)}")
        assertTrue(autoMerge(task).startsWith("WAITING 병합 전 리뷰를"), autoMerge(task))

        jdbcClient.sql("update task_fix set finished_at = finished_at - interval 6 minute").update()
        track()
        assertEquals("QUEUED RUNNING", "${status(task)} ${progress(goal)}")
        runNextTask.execute()
        track()
        assertEquals("PR_OPENED PERSON", "${status(task)} ${progress(goal)}")
    }

    @Test
    @DisplayName("백업에서 되살리면 끝나지 않은 Goal은 이어서 할지 묻는다. 이미 묻고 있던 것도 새로 묻는다")
    fun asksAfterRestoration() {
        val goals: List<Goal> = listOf(GoalStatus.ACTIVE, GoalStatus.LIMITED, GoalStatus.STOPPED).map { testGoals.create(viewer, project, it) }
        val asking: Goal = testGoals.create(viewer, project)
        transactionTemplate.executeWithoutResult { goalDesk.ask(checkNotNull(goalRepository.lock(asking.id)), GoalAsk("무엇을 쓸까요?", "", listOf("A", "B"), 1, "")) }
        jdbcClient.sql("insert into restoration (restored_at) values (now(6))").update()
        recoverInterruptedTasks.execute()

        assertEquals(listOf("ASKING", "ASKING", "STOPPED", "ASKING"), (goals + asking).map { checkNotNull(goalRepository.find(it.id)).status.name })
        assertTrue(goalQuestions.findAll(goals.last().id).isEmpty())
        val asked: List<GoalAnswer> = goalQuestions.findAll(asking.id)
        assertEquals(listOf(false, true), asked.map { it.isOpen })
        assertTrue("되살렸습니다" in asked.last().question)
    }

    @Test
    @DisplayName("끝나지 않은 Goal이 있는 프로젝트는 보관하지 않는다")
    fun refusesToArchive() {
        val paused: Project = testProjects.create(viewer, ProjectState.PAUSED)
        val goal: Goal = testGoals.create(viewer, paused, GoalStatus.LIMITED)
        assertThrows(ProjectBusyException::class.java) { archiveProject.execute(viewer, paused.id, paused.version) }
        move(goal, GoalStatus.STOPPED)
        archiveProject.execute(viewer, paused.id, paused.version)
    }

    @Test
    @DisplayName("나누는 작업은 지금 바퀴의 것만 다시 맡긴다. 멈춘 Goal의 작업을 사람이 다시 맡기면 Goal에서 빼고, 서버가 다시 시키지는 못한다")
    fun retriesWithinGoal() {
        val goal: Goal = goalWithIssues(1, round = 2)
        val plans: List<TaskId> = (1..2).map { round ->
            val plan: TaskId = submit(100, goal, TaskKind.PLAN, scope = "goal-plan-$round")
            goalRepository.appendRound(GoalRound(goal.id, round, plan, null, null, emptyList(), null, Instant.now(), null, null))
            plan
        }
        jdbcClient.sql("update task set status = 'FAILED', failure_cause = 'AGENT'").update()
        assertThrows(TaskNotRetryableException::class.java) { retryTask.execute(plans[0], viewer) }
        assertEquals("FAILED", status(plans[0]))
        assertNull(retryTask.execute(plans[1], viewer).failureCause)
        goalRepository.updateRound(goalRepository.findRounds(goal.id).last().copy(outcome = GoalOutcome.DONE))
        jdbcClient.sql("update task set status = 'FAILED'").update()
        assertThrows(TaskNotRetryableException::class.java) { retryTask.execute(plans[1], viewer) }

        val task: TaskId = submit(1)
        jdbcClient.sql("update task set status = 'CANCELED' where id = ?").param(task.value).update()
        move(goal, GoalStatus.STOPPED)
        assertThrows(TaskNotRetryableException::class.java) { taskRetrier.retry(task) }
        assertEquals("CANCELED", status(task))
        assertNull(retryTask.execute(task, viewer).goalId)
        assertTrue(runNextTask.execute())
        assertEquals("PR_OPENED", status(task))
    }

    @Test
    @DisplayName("보호 경로를 바꿔 사람이 병합할 목표의 PR은 충돌을 해결하는 동안 병합 차례를 차지하지 않는다")
    fun manualConflictDoesNotTakeTurn() {
        (1..2).forEach { goalWithIssues(it) }
        turnOn()
        pullRequests.files = { listOf(ChangedFile(if (it == 1) "services/payment/Pay.kt" else "src/Name.kt", null, removed = false, lines = 2, patch = "+a")) }
        val manual: TaskId = open(1)
        track(2)
        runNextTask.execute()
        track(2)
        assertEquals("HELD 보호 경로의 파일을 변경했습니다: `services/payment/Pay.kt`", autoMerge(manual))
        // 자동 병합할 PR은 리뷰까지 마치고 기준 branch의 CI만 기다린다.
        val auto: TaskId = open(2)
        ciRuns.status = { if (it == FakePullRequests.BASE) CiStatus.FAILED else CiStatus.PASSED }
        conflicted += 1
        push(1)
        workspaceManager.conflict = MergeConflict("CONFLICT (content): Merge conflict in README.md", emptyList())
        jdbcClient.sql("update pull_request set checked_at = now(6) where pr_number = 2").update()
        track(0)
        track(3)
        assertFalse(autoMerge(manual).startsWith("ACTIVE"), "${autoMerge(manual)} / ${autoMerge(auto)}")
    }

    @Test
    @DisplayName("목표의 PR만 자동 병합할 때, 판정만 하는 다른 PR은 목표의 PR을 막지 않는다")
    fun judgedDoesNotBlockGoal() {
        goalWithIssues(1)
        turnOn()
        val other: TaskId = open(50)
        val mine: TaskId = open(1)
        repeat(4) { track(2); runNextTask.execute(); runNextTask.execute() }
        track(2)
        assertEquals(1, pullRequests.merged.size)
        assertTrue(autoMerge(other).startsWith("HELD"), autoMerge(other))
    }

    @Test
    @DisplayName("목표의 PR을 리뷰하려다 껐으면 사람을 기다리고, 다시 켜면 한 번만 리뷰하고 병합한다")
    fun resumesGoalReview() {
        val goal: Goal = goalWithIssues(1)
        turnOn()
        val task: TaskId = open(1)
        track()
        assertEquals("QUEUED", status(task))
        chooseReviewMode.execute(viewer, project.id, ReviewMode.OFF)
        track(2)
        assertEquals("PR_OPENED PERSON", "${status(task)} ${progress(goal)}")
        chooseReviewMode.execute(viewer, project.id, ReviewMode.MERGE)
        track(2)
        assertEquals("QUEUED RUNNING", "${status(task)} ${progress(goal)}")
        runNextTask.execute()
        track(2)
        assertEquals(listOf("DROPPED", "APPROVED"), fixes(task).map { it.substringAfterLast(' ') })
        assertEquals("1 DONE", "${pullRequests.merged.size} ${progress(goal)}")
    }

    @Test
    @DisplayName("리뷰를 통과했지만 GitHub가 병합을 거절해 넘긴 목표의 PR이 충돌하면, 먼저 병합할 PR을 기다린 뒤 푼다")
    fun waitsForTurnAfterRefusal() {
        goalWithIssues(1)
        goalWithIssues(2)
        turnOn()
        val refused: TaskId = open(1)
        track(2)
        runNextTask.execute()
        val merge = pullRequests.merge
        pullRequests.merge = { MergeResult.Refused("Pull Request is not mergeable") }
        track(2)
        assertTrue(autoMerge(refused).startsWith("HELD GitHub가 병합을 거절했습니다"), autoMerge(refused))
        pullRequests.merge = merge
        ciRuns.status = { if (it == FakePullRequests.BASE) CiStatus.RUNNING else CiStatus.PASSED }
        val holder: TaskId = open(2)
        track(2)
        assertEquals("ACTIVE 기준 브랜치의 CI가 끝나기를 기다립니다.", autoMerge(holder))
        conflicted += 1
        changedAt[1] = Instant.now()
        workspaceManager.conflict = MergeConflict("CONFLICT (content): Merge conflict in README.md", emptyList())
        track(2)
        assertEquals(listOf("MERGE_REVIEW ${commit(1)} APPROVED"), fixes(refused), "차례가 아닌데 충돌을 풀기 시작했다: ${autoMerge(refused)}")
    }

    @Test
    @DisplayName("사람이 커밋을 추가해 사람이 병합할 목표의 PR은 충돌을 해결하는 동안 병합 차례를 차지하지 않는다")
    fun personCommitConflictDoesNotTakeTurn() {
        goalWithIssues(1)
        goalWithIssues(2)
        turnOn()
        val touched: TaskId = open(1)
        pullRequests.personCommits = 1
        push(1)
        conflicted += 1
        workspaceManager.conflict = MergeConflict("CONFLICT (content): Merge conflict in README.md", emptyList())
        track(2)
        assertEquals("QUEUED", status(touched))
        assertFalse(autoMerge(touched).startsWith("ACTIVE"), autoMerge(touched))
    }

    // 목표의 PR만 병합하게 켠다. 테스트의 PR은 코드를 바꾼다.
    private fun turnOn(): AutoMergePolicy = saveAutoMerge.execute(viewer, project.id, AutoMergePolicy.DEFAULT.copy(mode = ReviewMode.MERGE, goalOnly = true, scope = MergeScope.SMALL_CHANGES))

    // 병합 전 리뷰의 검증이 한 번 실패하고, 다시 할 때가 됐다.
    private fun failReview() {
        checkRunner.behavior = { CheckResult(passed = false, reason = "exit 1", output = "LoginTest FAILED") }
        assertTrue(runNextTask.execute())
        checkRunner.behavior = { CheckResult(passed = true) }
        jdbcClient.sql("update task_fix set finished_at = finished_at - interval 6 minute").update()
    }

    private fun review(text: String, verdict: String) {
        agentRunner.behavior = { job: AgentJob ->
            prompts += job.prompt
            AgentResult(AgentOutcome.SUCCEEDED, finalResponse = "$text\n$verdict", sessionId = "session-1", cliVersion = "1.2.3")
        }
        assertTrue(runNextTask.execute())
    }

    // 기준 branch가 바뀌어 충돌했고, 서버가 풀어 새 commit을 더했다.
    private fun resolveConflict(number: Int) {
        val before: Int = rows("select result from task_fix where kind = 'CONFLICT' and result = 'PUSHED'").size
        checkRunner.behavior = { CheckResult(passed = true) }
        conflicted += number
        changedAt[number] = Instant.now()
        workspaceManager.conflict = MergeConflict("CONFLICT (content): Merge conflict in README.md", emptyList())
        track(2)
        answer(cost = "0.1")
        runNextTask.execute()
        assertEquals(before + 1, rows("select result from task_fix where kind = 'CONFLICT' and result = 'PUSHED'").size)
        conflicted -= number
        workspaceManager.conflict = null
        push(number)
    }

    private fun goalWithIssues(vararg issues: Int, budget: String = "30", round: Int = 1): Goal =
        testGoals.create(viewer, project, budgetUsd = BigDecimal(budget), round = round).also { goal -> issues.forEach { testGoals.addIssue(goal, it, issueNumber = it) } }

    private fun move(goal: Goal, status: GoalStatus) {
        goalRepository.update(checkNotNull(goalRepository.find(goal.id)).copy(status = status, endedAt = Instant.now().takeIf { status.isEnded }))
    }

    // 다른 곳에서 Goal을 바꾸고 아직 commit하지 않은 사이에 action을 시작한다.
    private fun <T> whileLocking(goal: Goal, status: GoalStatus, action: () -> T): CompletableFuture<T> = checkNotNull(
        transactionTemplate.execute {
            goalRepository.lock(goal.id)
            move(goal, status)
            CompletableFuture.supplyAsync(action).also {
                Thread.sleep(500)
                assertFalse(it.isDone, "Goal을 기다리지 않았다")
            }
        },
    )

    private fun submit(issue: Int, goal: Goal? = null, kind: TaskKind = TaskKind.CHANGE, scope: String? = null): TaskId =
        taskSubmitter.submit(TaskOrder(projectCatalog.getReady(project.ref), issue, scope, null, "kotlin-backend", emptyList(), kind, goal?.id)).task.id

    // 작업을 맡겨 PR까지 연다.
    private fun open(issue: Int): TaskId = submit(issue).also {
        assertTrue(runNextTask.execute())
        assertEquals("PR_OPENED", status(it))
    }

    // cost가 없으면 얼마를 썼는지 알려 주지 않는다. 리뷰는 늘 통과시킨다.
    private fun answer(cost: String?, outcome: AgentOutcome = AgentOutcome.SUCCEEDED, onRun: () -> Unit = {}) {
        agentRunner.behavior = { job: AgentJob ->
            prompts += job.prompt
            budgets += job.assignment.agent.profile.budgetUsd.stripTrailingZeros().toPlainString()
            onRun()
            val usage: AgentUsage? = cost?.let { AgentUsage(listOf(ModelUsage("some-model", 1, 1, 0, 0, BigDecimal(it))), complete = true) }
            AgentResult(outcome, finalResponse = if ("VERDICT" in job.prompt) "무엇을 바꿨다.\nGRADE: T2\nVERDICT: MERGE" else "고쳤다", failureReason = "실패했다".takeIf { outcome != AgentOutcome.SUCCEEDED }, usage = usage)
        }
    }

    // 바뀐 CI와 commit은 처음 본 뒤 한 번 더 보아야 움직인다.
    private fun track(times: Int = 1) = repeat(times + 1) { trackPullRequests.execute() }

    private fun push(number: Int) {
        versions[number] = versions.getValue(number) + 1
        changedAt[number] = Instant.now()
    }

    private fun commit(number: Int): String = "$number${versions.getValue(number)}".padEnd(40, 'a')

    private fun snapshot(number: Int): PullRequestSnapshot {
        val isMerged: Boolean = number in merged
        val updated: Instant = changedAt[number] ?: FakePullRequests.OPENED_AT
        return PullRequestSnapshot(
            if (isMerged) PullRequestState.MERGED else PullRequestState.OPEN, commit(number), FakePullRequests.OPENED_AT, updated.takeIf { isMerged }, updated,
            conflicted = if (number in calculating) null else number in conflicted, isDraft = false, "main", Mergeability.READY, mergeCommit = FakePullRequests.MERGE_COMMIT.takeIf { isMerged },
        )
    }

    // Goal의 하나뿐인 이슈가 어디까지 왔는지.
    private fun progress(goal: Goal): String = goalProgressReader.read(goal).single().state.name

    private fun read(id: TaskId): Task = checkNotNull(taskRepository.find(id))

    private fun status(id: TaskId): String = read(id).status.name

    private fun fixes(id: TaskId): List<String> = rows("select concat(kind, ' ', head_commit, ' ', coalesce(result, '-')) from task_fix where task_id = '${id.value}' order by fix_number")

    private fun autoMerge(id: TaskId): String = checkNotNull(getTask.execute(id, viewer).autoMerge).let { "${it.status} ${it.reason ?: it.mergeCommit}" }

    private fun assertAmount(expected: String, actual: BigDecimal) = assertEquals(0, BigDecimal(expected).compareTo(actual), "$expected != $actual")

    private fun count(table: String): Int = jdbcClient.sql("select count(*) from $table").query(Int::class.java).single()

    private fun rows(sql: String): List<String> = jdbcClient.sql(sql).query(String::class.java).list().filterNotNull()

    companion object {
        // ade.app.operator-id.
        private const val OPERATOR = 7L
    }
}
