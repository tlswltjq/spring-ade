package com.ade.application

import com.ade.FakeCiRuns
import com.ade.FakeGoalConfiguration
import com.ade.FakePullRequests
import com.ade.FakeWorkerConfiguration
import com.ade.MySqlTestConfiguration
import com.ade.TestGoals
import com.ade.TestLogin
import com.ade.TestProjects
import com.ade.domain.CiStatus
import com.ade.domain.Goal
import com.ade.domain.GoalAdvancer
import com.ade.domain.GoalEndedException
import com.ade.domain.GoalGate
import com.ade.domain.GoalHold
import com.ade.domain.GoalInstructionLimitException
import com.ade.domain.GoalIssue
import com.ade.domain.GoalIssueStatus
import com.ade.domain.GoalAnswer
import com.ade.domain.GoalObstacle
import com.ade.domain.GoalOutcome
import com.ade.domain.GoalQuestions
import com.ade.domain.GoalReviser
import com.ade.domain.GoalRound
import com.ade.domain.InvalidGoalException
import com.ade.domain.Project
import com.ade.domain.PullRequestSnapshot
import com.ade.domain.PullRequestState
import com.ade.domain.SubmissionKey
import com.ade.domain.TaskId
import com.ade.domain.TaskOrder
import com.ade.domain.TaskReader
import com.ade.domain.Viewer
import com.ade.storage.GoalRepository
import com.ade.storage.TaskRepository
import com.ade.testAgent
import java.math.BigDecimal
import java.time.Instant
import java.util.UUID
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.jdbc.core.simple.JdbcClient

// 진행 중인 Goal의 지시를 바꾸는 일. 둘레의 것은 AdvanceGoalsTest와 같은 가짜다. 나누는 agent의 답을 저장하는 것은 GoalPlanTest가 본다.
@Tag("db")
@Import(MySqlTestConfiguration::class, FakeWorkerConfiguration::class, TestProjects::class, TestLogin::class, TestGoals::class, FakeGoalConfiguration::class)
@SpringBootTest(properties = ["ade.mode=app", "ade.app.operator-id=7", "ade.worker.enabled=true", "ade.worker.initial-delay=1h", "ade.default-agent=goal-author", "ade.goal.max-rounds=3", "ade.goal.max-issues=4"])
class ReviseGoalTest(
    @param:Autowired private val testProjects: TestProjects,
    @param:Autowired private val testGoals: TestGoals,
    @param:Autowired private val fakes: FakeGoalConfiguration,
    @param:Autowired private val ciRuns: FakeCiRuns,
    @param:Autowired private val pullRequests: FakePullRequests,
    @param:Autowired private val registerAgent: RegisterAgent,
    @param:Autowired private val startGoal: StartGoal,
    @param:Autowired private val stopGoal: StopGoal,
    @param:Autowired private val reviseGoal: ReviseGoal,
    @param:Autowired private val advanceGoals: AdvanceGoals,
    @param:Autowired private val goalAdvancer: GoalAdvancer,
    @param:Autowired private val goalGate: GoalGate,
    @param:Autowired private val questions: GoalQuestions,
    @param:Autowired private val goalRepository: GoalRepository,
    @param:Autowired private val taskRepository: TaskRepository,
    @param:Autowired private val taskReader: TaskReader,
    @param:Autowired private val jdbcClient: JdbcClient,
) {
    private val viewer: Viewer = testProjects.viewer()
    private lateinit var project: Project
    private lateinit var goal: Goal

    // 같은 DB를 쓰는 다른 테스트가 작업을 지울 수 있게 끝난 뒤에도 지운다.
    @AfterEach
    fun clean() {
        testGoals.clean()
        listOf("submission_key", "auto_merge", "project_auto_merge", "reply", "pull_request", "task_fix", "task_attempt", "task_prior", "task").forEach { jdbcClient.sql("delete from $it").update() }
        jdbcClient.sql("update project set state = 'ARCHIVED'").update()
    }

    @BeforeEach
    fun start() {
        clean()
        fakes.reset()
        ciRuns.reset()
        ciRuns.status = { CiStatus.PASSED }
        pullRequests.reset()
        listOf(AUTHOR, FakeGoalConfiguration.PLANNER).forEach { registerAgent.execute(testAgent(name = it, resource = "claude-main")) }
        project = testProjects.create(viewer)
        jdbcClient.sql("insert into project_auto_merge (project_id, enabled, reviewer, merge_method, max_files, max_lines, protected_paths, version, updated_at) values (?, true, 'merge-reviewer', 'MERGE', 10, 300, '', 1, now(6))").param(project.id.value).update()
        goal = begin("로그인에 실패하면 이유를 보여 준다")
        stepUntilWaiting()
    }

    @Test
    @DisplayName("지시를 더하면 새로 실행하거나 병합하지 않고 다시 나눈다. 하던 이슈는 버리지 않고, 이 바퀴는 상한에 세지 않는다")
    fun replans() {
        plan(GoalOutcome.ISSUES, listOf(null, null, 2))
        stepUntilWaiting()
        openPullRequest(101)
        assertEquals(listOf(102), ready())
        revise("  기록은 남기지 않는다  ")

        // 옮기기 전에도 바로 멈춘다.
        assertEquals(emptyList<Int>(), ready())
        assertEquals(GoalHold.REVISING, goalGate.findStop(goal.id))
        assertEquals(listOf("기록은 남기지 않는다 ${viewer.login} null"), instructions())
        assertEquals(listOf("100 받음"), rows("select concat(issue_number, if(body like '%지시를 더했다**(`${viewer.login}`)%기록은 남기지 않는다', ' 받음', body)) from reply"))

        assertEquals(2, stepUntilWaiting())
        assertEquals("ACTIVE 2", describe())
        assertEquals(4, read().limits.rounds)
        assertEquals(listOf("1 1 OPEN", "2 1 OPEN", "3 1 OPEN"), states())
        assertEquals(listOf("PR_OPENED", "QUEUED", "QUEUED"), listOf(101, 102, 103).map { statusOf(it) })
        // 나누는 작업만 한다.
        assertEquals(listOf(100), ready())

        // 아직 시작하지 않은 나누는 작업은 뒤에 더한 것도 본다. 같은 글을 두 번 보내면 하나다.
        repeat(2) { revise("화면은 그대로 둔다") }
        assertEquals(0, stepUntilWaiting())
        assertEquals(listOf("기록은 남기지 않는다 ${viewer.login} null", "화면은 그대로 둔다 ${viewer.login} null"), instructions())
    }

    @Test
    @DisplayName("하지 않기로 한 이슈의 작업을 취소하고 PR을 닫을 때까지 병합하지 않는다. 닫은 까닭은 PR에 한 번만 적는다")
    fun withdraws() {
        plan(GoalOutcome.ISSUES, listOf(null, null, null))
        stepUntilWaiting()
        openPullRequest(101)
        // 이미 push를 시작해 취소할 수 없다.
        jdbcClient.sql("update task set status = 'RUNNING', cancel_state = 'CLOSED' where issue_number = 102").update()
        revise("기록은 남기지 않는다")
        stepUntilWaiting()
        stopIssues(1, 2)

        assertEquals(0, stepUntilWaiting())
        assertEquals(listOf(201), pullRequests.closed)
        assertEquals(GoalHold.REVISING, goalGate.findStop(goal.id))
        // 그 작업이 PR을 열었다. 앞의 PR은 또 닫지 않는다.
        jdbcClient.sql("update task set cancel_state = 'AVAILABLE' where issue_number = 102").update()
        openPullRequest(102)
        advanceGoals.execute()
        assertEquals(listOf(201, 202), pullRequests.closed)
        assertNull(goalGate.findStop(goal.id))
        assertEquals(listOf("201", "202"), rows("select issue_number from reply where body like '%하지 않기로 했고, PR을 닫는다%이유: 지시와 어긋난다' order by issue_number"))
        assertEquals(listOf("1 1 WITHDRAWN", "2 1 WITHDRAWN", "3 2 OPEN"), states())
        assertEquals(listOf(101, 102), fakes.closed)
        assertEquals(listOf(103), ready())

        // 사람이 다시 연 PR은 닫지 않는다.
        pullRequests.closed.clear()
        jdbcClient.sql("update pull_request set state = 'OPEN', ended_at = null where pr_number = 201").update()
        revise("또 바꾼다")
        stepUntilWaiting()
        stopIssues()
        stepUntilWaiting()
        assertEquals(emptyList<Int>(), pullRequests.closed)
    }

    @Test
    @DisplayName("그만두려는데 이미 병합됐으면 끝난 것이다. 닫지 못하면 멈춰 둔 채로 다시 한다")
    fun keepsMerged() {
        plan(GoalOutcome.ISSUES, listOf(null, null))
        stepUntilWaiting()
        listOf(101, 102).forEach { openPullRequest(it) }
        revise("기록은 남기지 않는다")
        stepUntilWaiting()
        stopIssues(1, 2)
        val opened: (Int) -> PullRequestSnapshot = pullRequests.read
        pullRequests.read = { number ->
            if (number == 201) PullRequestSnapshot(PullRequestState.MERGED, "head", Instant.now(), Instant.now(), Instant.now(), mergeCommit = "abc")
            else error("GitHub가 거절했다")
        }
        advanceGoals.execute()
        assertEquals(emptyList<Int>(), pullRequests.closed)
        assertEquals(GoalHold.REVISING, goalGate.findStop(goal.id))
        pullRequests.read = opened
        advanceGoals.execute()
        assertEquals(listOf(202), pullRequests.closed)
        assertNull(goalGate.findStop(goal.id))
        assertEquals("DONE", reviseGoal.execute(viewer, project.id, goal.id, "더").issues.first().progress.state.name)
    }

    @Test
    @DisplayName("한 이슈에 PR이 여럿이면 모두 닫는다. 하나를 닫지 못해도 나머지는 닫고, 다 닫을 때까지 멈춰 둔다. 다시 해도 까닭은 PR마다 한 번만 적는다")
    fun withdrawsEveryPullRequest() {
        plan(GoalOutcome.ISSUES, listOf(null, null))
        stepUntilWaiting()
        openPullRequest(102)
        openPullRequest(101)
        // 사람이 "/ade 별도 작업"으로 따로 맡긴 것.
        val another: String = testProjects.insertTask(project, "PR_OPENED", issue = 101)
        jdbcClient.sql("update task set goal_id = ? where id = ?").params(goal.id.value, another).update()
        jdbcClient.sql("insert into pull_request (task_id, pr_number, state, head_commit, conflicted, person_commits, opened_at) values (?, 301, 'OPEN', 'head', false, 0, now(6))").param(another).update()
        revise("기록은 남기지 않는다")
        stepUntilWaiting()
        stopIssues(1, 2)

        pullRequests.refusesClose = setOf(201)
        repeat(3) { advanceGoals.execute() }
        assertEquals(setOf(202, 301), pullRequests.closed.toSet())
        assertEquals(GoalHold.REVISING, goalGate.findStop(goal.id))
        assertEquals(emptyList<Int>(), fakes.closed.filter { it == 101 })
        pullRequests.refusesClose = emptySet()
        advanceGoals.execute()
        assertEquals(listOf(201, 202, 301), pullRequests.closed.sorted())
        assertNull(goalGate.findStop(goal.id))
        assertEquals(listOf("201", "202", "301"), rows("select issue_number from reply where body like '%PR을 닫는다%' order by issue_number"))
        // 사람이 다시 열어도 서버가 병합하지는 않는다.
        assertTrue(goalGate.isWithdrawn(taskReader.read(TaskId(another))))
    }

    @Test
    @DisplayName("끝났다고 본 뒤에 그만두려던 PR이 이미 병합된 것을 알았으면, 끝내지 않고 다시 나눈다")
    fun replansWhenMergedBeforeClosing() {
        plan(GoalOutcome.ISSUES, listOf(null))
        stepUntilWaiting()
        openPullRequest(101)
        revise("기록은 남기지 않는다")
        stepUntilWaiting()
        stopIssues(1)
        goalRepository.updateRound(goalRepository.findRounds(goal.id).last().copy(outcome = GoalOutcome.DONE))
        pullRequests.read = { PullRequestSnapshot(PullRequestState.MERGED, "head", Instant.now(), Instant.now(), Instant.now(), mergeCommit = "abc") }
        stepUntilWaiting()
        assertEquals("ACTIVE 3", describe())
        assertNull(read().revisingSince)
        assertEquals(emptyList<Int>(), pullRequests.closed)
        // 한 일로 적는다. GitHub의 이슈를 닫지 못해도 되풀이하지 않는다. 버린 바퀴는 횟수에서 빼지 않는다.
        assertEquals(listOf("1 1 DONE"), states())
        assertEquals(5, read().limits.rounds)
    }

    @Test
    @DisplayName("앞의 지시만 보고 나누던 agent는 기다리지 않고 취소한다. 바뀔 때마다 바퀴를 끊어도 병합한 것이 없다고 묻지 않는다")
    fun cancelsStalePlan() {
        repeat(3) { round ->
            run(100)
            revise("바꾼다 $round")
            stepUntilWaiting()
            // 취소한 agent가 멈춘 뒤에 시작한다.
            assertEquals("ACTIVE ${round + 1}", describe())
            assertEquals(1, jdbcClient.sql("update task set status = 'CANCELED', cancel_state = 'AVAILABLE' where status = 'RUNNING' and cancel_state = 'REQUESTED'").update())
            stepUntilWaiting()
            assertEquals("ACTIVE ${round + 2}", describe())
        }
        assertEquals(listOf("CANCELED", "CANCELED", "CANCELED", "QUEUED"), rows("select status from task where kind = 'PLAN' order by created_at"))
        assertNull(openQuestion())
        // 지시를 더한 뒤에 시작한 agent의 답은 기다린다.
        run(100)
        assertEquals(0, stepUntilWaiting())
        // 그 뒤로도 나누지 못하면 두 번 만에 묻는다.
        failPlan()
        stepUntilWaiting()
        assertEquals("ACTIVE 5", describe())
        failPlan()
        stepUntilWaiting()
        assertEquals(GoalObstacle.STUCK.question, openQuestion())
    }

    @Test
    @DisplayName("할 수 없게 된 이슈는 다음 바퀴로 이어 가지 않고 까닭을 남긴다")
    fun dropsDead() {
        plan(GoalOutcome.ISSUES, listOf(null, 1, null))
        stepUntilWaiting()
        fail(101, "CHECK_FAILED")
        openPullRequest(103, "MERGED")
        revise("바꾼다")
        stepUntilWaiting()
        assertEquals(listOf("1 1 DROPPED", "2 1 DROPPED", "3 1 DONE"), states())
        assertEquals("CANCELED", statusOf(102))
    }

    @Test
    @DisplayName("끝났다고 보고 CI를 기다리는 사이에 바꾸면 끝내지 않고 다시 나눈다")
    fun doesNotFinish() {
        plan(GoalOutcome.DONE)
        revise("하나 더 한다")
        stepUntilWaiting()
        assertEquals("ACTIVE 2", describe())
    }

    @Test
    @DisplayName("묻고 있을 때 바꾸면 질문을 거두고 다시 나눈다. 이미 받은 답은 따른다")
    fun withdrawsQuestion() {
        plan(GoalOutcome.ISSUES, listOf(null))
        stepUntilWaiting()
        openPullRequest(101, "CLOSED")
        stepUntilWaiting()
        assertEquals(GoalObstacle.PERSON.question, openQuestion())
        revise("바꾼다")
        assertNull(openQuestion())
        stepUntilWaiting()
        assertEquals("ACTIVE 2", describe())

        // 비용의 상한에 닿으면 바꿔도 넘지 않고 묻는다. 답한 뒤에 바꿔도 답이 사라지지 않는다.
        plan(GoalOutcome.ISSUES, listOf(null))
        markSeen()
        fakes.spentUsd = BigDecimal(30)
        stepUntilWaiting()
        assertEquals("LIMITED 2", describe())
        revise("또 바꾼다")
        stepUntilWaiting()
        assertEquals("LIMITED 2", describe())
        answer(GoalObstacle.BUDGET.carryOn)
        revise("한 번 더 바꾼다")
        stepUntilWaiting()
        assertEquals("ACTIVE 3", describe())
        assertEquals(0, BigDecimal(60).compareTo(read().limits.budgetUsd))
    }

    @Test
    @DisplayName("백업에서 되살려 묻는 것은 지시를 바꿔도 거두지 않는다. 기준 branch가 바뀌었으면 이어 온 이슈도 그만둔다")
    fun asksBeforeRevising() {
        plan(GoalOutcome.ISSUES, listOf(null))
        stepUntilWaiting()
        revise("바꾼다")
        stepUntilWaiting()
        assertEquals(listOf("1 1 OPEN"), states())
        jdbcClient.sql("update goal set base_branch = 'old' where id = ?").param(goal.id.value).update()
        stepUntilWaiting()
        assertEquals(GoalObstacle.BASE_BRANCH.question, openQuestion())
        answer(GoalObstacle.BASE_BRANCH.carryOn)
        stepUntilWaiting()
        assertEquals("ACTIVE 3", describe())
        assertEquals(listOf("1 2 DROPPED"), states())
        assertEquals("CANCELED", statusOf(101))

        jdbcClient.sql("update goal set status = 'ASKING', note = ? where id = ?").params(GoalObstacle.RESTORED.question, goal.id.value).update()
        revise("또 바꾼다")
        assertEquals("ASKING 3", describe())
    }

    @Test
    @DisplayName("끝났거나 멈추라고 답한 목표, 빈 글, 너무 긴 글, 너무 잦은 것은 받지 않는다")
    fun refuses() {
        assertThrows<InvalidGoalException> { revise("  ") }
        assertThrows<InvalidGoalException> { revise("가".repeat(TaskOrder.MAX_INSTRUCTION_LENGTH + 1)) }
        repeat(GoalReviser.MAX_INSTRUCTIONS) { revise("가".repeat(TaskOrder.MAX_INSTRUCTION_LENGTH - 2) + it) }
        assertThrows<GoalInstructionLimitException> { revise("하나 더") }
        jdbcClient.sql("delete from goal_instruction").update()

        plan(GoalOutcome.ISSUES, listOf(null))
        jdbcClient.sql("update goal set revising_since = null").update()
        stepUntilWaiting()
        openPullRequest(101, "CLOSED")
        stepUntilWaiting()
        // 물은 것을 취소하라는 답일 수 있다. 되돌릴 수 없으므로 뚜렷할 때만 멈춘다.
        assertEquals(listOf(true, false, false), listOf("그만", "취소해 주세요", "정지합니다").map { GoalObstacle.isStop(GoalAnswer("무엇으로 할까", it, isOpen = false)) })
        answer("그만")
        assertThrows<GoalEndedException> { revise("바꾼다") }
        stopGoal.execute(viewer, project.id, goal.id)
        assertThrows<GoalEndedException> { revise("바꾼다") }
        assertEquals(emptyList<String>(), instructions())
    }

    private fun revise(text: String) {
        reviseGoal.execute(viewer, project.id, goal.id, text)
    }

    private fun instructions(): List<String> = goalRepository.findInstructions(goal.id).map { "${it.text} ${it.by} ${it.round}" }

    private fun ready(): List<Int> = taskRepository.findReady().map { it.issueNumber }

    private fun states(): List<String> = issues().map { "${it.number} ${it.round} ${it.status}" }

    // 바뀐 지시를 본 답을 저장한 것처럼 적는다(GoalPlanRecorder). 나머지는 이어 간다.
    private fun stopIssues(vararg numbers: Int) {
        plan(GoalOutcome.ISSUES)
        val round: Int = read().round
        issues().filter { it.status == GoalIssueStatus.OPEN }
            .forEach { goalRepository.updateIssue(if (it.number in numbers) it.copy(status = GoalIssueStatus.WITHDRAWN, reason = "지시와 어긋난다") else it.copy(round = round)) }
        goalRepository.markInstructionsSeen(goal.id, round)
    }

    private fun markSeen() {
        goalRepository.markInstructionsSeen(goal.id, read().round)
        goalRepository.update(read().copy(revisingSince = null))
    }

    // 그 이슈의 작업을 agent가 하고 있는 것처럼 적는다.
    private fun run(issue: Int) {
        val task: String = taskOf(issue)
        jdbcClient.sql("update task set status = 'RUNNING' where id = ?").param(task).update()
        jdbcClient.sql("insert into task_attempt (id, task_id, attempt_number, status, agent_name, executor, model, resource_name, billing, started_at) values (?, ?, 1, 'RUNNING', ?, 'CLAUDE_CLI', 'm', 'claude-main', 'API_KEY', now(6))").params("att_" + UUID.randomUUID().toString().replace("-", ""), task, FakeGoalConfiguration.PLANNER).update()
    }

    private fun failPlan() {
        jdbcClient.sql("update task set status = 'FAILED', failure_reason = '읽지 못했다', failure_cause = 'PLAN_UNREADABLE' where id = ?").param(goalRepository.findRounds(goal.id).last().taskId.value).update()
    }

    private fun begin(instruction: String): Goal = startGoal.execute(viewer, project.id, SubmissionKey(UUID.randomUUID().toString()), instruction).goal

    // 옮긴 걸음의 수.
    private fun stepUntilWaiting(): Int {
        var steps = 0
        while (goalAdvancer.advance(goal.id)) check(++steps < 30) { "끝없이 옮긴다: ${describe()}" }
        return steps
    }

    private fun read(): Goal = checkNotNull(goalRepository.find(goal.id))

    private fun describe(): String = read().let { "${it.status} ${it.round}" }

    private fun issues(): List<GoalIssue> = goalRepository.findIssues(goal.id)

    private fun openQuestion(): String? = questions.findAll(goal.id).lastOrNull { it.isOpen }?.question

    private fun answer(text: String) = testGoals.answer(goal, text)

    // 나누는 작업이 끝난 것처럼 적는다. afters는 새 이슈마다 이번 바퀴에서 몇 번째 이슈를 기다리는지다.
    private fun plan(outcome: GoalOutcome, afters: List<Int?> = emptyList()) {
        val round: GoalRound = goalRepository.findRounds(goal.id).last()
        val first: Int = issues().size
        jdbcClient.sql("update task set status = 'NO_CHANGES' where id = ?").param(round.taskId.value).update()
        afters.forEachIndexed { index, after -> testGoals.addIssue(goal, number = first + index + 1, after = after?.let { first + it }, issueNumber = null, round = round.number) }
        goalRepository.updateRound(round.copy(outcome = outcome, summary = "나눴다", baseCommit = "abcdef1234", plannedAt = Instant.now()))
    }

    private fun fail(issue: Int, cause: String) {
        jdbcClient.sql("update task set status = 'FAILED', failure_reason = '실패한 까닭', failure_cause = ? where id = ?").params(cause, taskOf(issue)).update()
    }

    // PR의 번호는 이슈의 번호에 100을 더한 것이다.
    private fun openPullRequest(issue: Int, state: String = "OPEN") {
        val task: String = taskOf(issue)
        jdbcClient.sql("update task set status = 'PR_OPENED', pr_url = ?, updated_at = now(6) where id = ?").params("https://github.com/octo/sample/pull/${issue + 100}", task).update()
        jdbcClient.sql("insert into pull_request (task_id, pr_number, state, head_commit, conflicted, person_commits, opened_at, ended_at) values (?, ?, ?, 'head', false, 0, now(6), if(? = 'OPEN', null, now(6)))").params(task, issue + 100, state, state).update()
    }

    private fun taskOf(issue: Int): String = rows("select id from task where issue_number = $issue order by created_at desc limit 1").single()

    private fun statusOf(issue: Int): String = rows("select status from task where issue_number = $issue order by created_at desc limit 1").single()

    private fun rows(sql: String): List<String> = jdbcClient.sql(sql).query(String::class.java).list().filterNotNull()

    companion object {
        private const val AUTHOR = "goal-author"
    }
}
