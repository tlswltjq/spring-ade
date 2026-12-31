package com.ade.application

import com.ade.FakeCiRuns
import com.ade.FakeGoalConfiguration
import com.ade.FakeWorkerConfiguration
import com.ade.MySqlTestConfiguration
import com.ade.TestGoals
import com.ade.TestLogin
import com.ade.TestProjects
import com.ade.domain.AgentReader
import com.ade.domain.AgentRejectedException
import com.ade.domain.AgentRejection
import com.ade.domain.CiStatus
import com.ade.domain.Goal
import com.ade.domain.GoalAdvancer
import com.ade.domain.GoalAsk
import com.ade.domain.GoalDesk
import com.ade.domain.GoalEndedException
import com.ade.domain.GoalFinisher
import com.ade.domain.GoalIssue
import com.ade.domain.GoalIssueStatus
import com.ade.domain.GoalObstacle
import com.ade.domain.GoalOutcome
import com.ade.domain.GoalPlannerRegistrar
import com.ade.domain.GoalProgressReader
import com.ade.domain.GoalQuestions
import com.ade.domain.GoalRound
import com.ade.domain.GoalSpending
import com.ade.domain.GoalStatus
import com.ade.domain.GoalStep
import com.ade.domain.GoalStepChooser
import com.ade.domain.GoalView
import com.ade.domain.Project
import com.ade.domain.ProjectCatalog
import com.ade.domain.Publication
import com.ade.domain.ReviewMode
import com.ade.domain.SubmissionKey
import com.ade.domain.TaskId
import com.ade.domain.TaskReader
import com.ade.domain.TaskStage
import com.ade.domain.Viewer
import com.ade.storage.AutoMergeRepository
import com.ade.storage.GoalRepository
import com.ade.storage.TaskRepository
import com.ade.testAgent
import java.math.BigDecimal
import java.time.Clock
import java.time.Instant
import java.util.UUID
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.mockito.Mockito.mock
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.transaction.support.TransactionTemplate

// 지시 하나를 나누고, 차례로 맡기고, 끝날 때까지 되풀이하는 일. 이슈 만들기, 비용 세기, 나누는 agent는 가짜이고, 작업과 PR의 끝은 DB에 바로 적는다.
// 걸음마다 상태를 DB에서 새로 읽으므로, 한 걸음씩 옮기는 것이 서버가 걸음 사이마다 멈췄다 켜진 것과 같다.
@Tag("db")
@Import(MySqlTestConfiguration::class, FakeWorkerConfiguration::class, TestProjects::class, TestLogin::class, TestGoals::class, FakeGoalConfiguration::class)
@SpringBootTest(properties = ["ade.mode=app", "ade.app.operator-id=7", "ade.worker.enabled=true", "ade.worker.initial-delay=1h", "ade.default-agent=goal-author", "ade.goal.max-rounds=3", "ade.goal.max-issues=4"])
class AdvanceGoalsTest(
    @param:Autowired private val testProjects: TestProjects,
    @param:Autowired private val testGoals: TestGoals,
    @param:Autowired private val fakes: FakeGoalConfiguration,
    @param:Autowired private val ciRuns: FakeCiRuns,
    @param:Autowired private val registerAgent: RegisterAgent,
    @param:Autowired private val startGoal: StartGoal,
    @param:Autowired private val stopGoal: StopGoal,
    @param:Autowired private val getGoal: GetGoal,
    @param:Autowired private val acceptNoChange: AcceptNoChange,
    @param:Autowired private val advanceGoals: AdvanceGoals,
    @param:Autowired private val goalAdvancer: GoalAdvancer,
    @param:Autowired private val goalDesk: GoalDesk,
    @param:Autowired private val goalFinisher: GoalFinisher,
    @param:Autowired private val questions: GoalQuestions,
    @param:Autowired private val autoMergeRepository: AutoMergeRepository,
    @param:Autowired private val goalRepository: GoalRepository,
    @param:Autowired private val taskRepository: TaskRepository,
    @param:Autowired private val taskReader: TaskReader,
    @param:Autowired private val goalProgressReader: GoalProgressReader,
    @param:Autowired private val goalPlannerRegistrar: GoalPlannerRegistrar,
    @param:Autowired private val goalSpending: GoalSpending,
    @param:Autowired private val agentReader: AgentReader,
    @param:Autowired private val projectCatalog: ProjectCatalog,
    @param:Autowired private val transactionTemplate: TransactionTemplate,
    @param:Autowired private val jdbcClient: JdbcClient,
) {
    private val viewer: Viewer = testProjects.viewer()
    private lateinit var project: Project
    private lateinit var goal: Goal

    // 같은 DB를 쓰는 다른 테스트가 작업을 지울 수 있게 끝난 뒤에도 지운다.
    @AfterEach
    fun clean() {
        testGoals.clean()
        listOf("submission_key", "auto_merge", "project_auto_merge", "reply", "pull_request", "task_fix", "task_prior", "task").forEach { jdbcClient.sql("delete from $it").update() }
        jdbcClient.sql("update project set state = 'ARCHIVED'").update()
    }

    @BeforeEach
    fun start() {
        clean()
        fakes.reset()
        ciRuns.reset()
        ciRuns.status = { CiStatus.PASSED }
        listOf(AUTHOR, FakeGoalConfiguration.PLANNER).forEach { registerAgent.execute(testAgent(name = it)) }
        project = testProjects.create(viewer)
        jdbcClient.sql("insert into project_auto_merge (project_id, mode, reviewer, merge_method, max_files, max_lines, protected_paths, version, updated_at) values (?, 'MERGE', 'merge-reviewer', 'MERGE', 10, 300, '', 1, now(6))").param(project.id.value).update()
        goal = begin("로그인에 실패하면 이유를 보여 준다")
    }

    @Test
    @DisplayName("한 걸음마다 멈췄다 켜도 이슈와 작업을 하나씩만 만들고, 앞의 이슈가 병합되면 다음 바퀴에서 끝났는지 본 뒤 끝낸다")
    fun drivesToTheEnd() {
        assertEquals("ACTIVE 0", describe())
        // Goal의 이슈, 나누는 작업.
        assertEquals(2, stepUntilWaiting())
        assertEquals(listOf("Goal"), fakes.published)
        assertEquals(listOf("PLAN QUEUED 100 goal-plan ${FakeGoalConfiguration.PLANNER}"), tasks())
        assertEquals(0, stepUntilWaiting())

        plan(GoalOutcome.ISSUES, listOf(null, 1))
        // 이슈 둘을 만들고 맡긴다.
        assertEquals(4, stepUntilWaiting())
        assertEquals(listOf("Goal", "이슈 1", "이슈 2"), fakes.published)
        assertEquals(listOf("PLAN NO_CHANGES 100 goal-plan ${FakeGoalConfiguration.PLANNER}", "CHANGE QUEUED 101  $AUTHOR", "CHANGE QUEUED 102  $AUTHOR"), tasks())
        assertEquals(taskOf(101), rows("select link.prior_id from task_prior link join task t on t.id = link.task_id where issue_number = 102").single())
        assertEquals(listOf(goal.id.value), rows("select distinct goal_id from task"))

        openPullRequest(101, "OPEN")
        assertEquals(0, stepUntilWaiting())
        merge(101)
        assertEquals(1, stepUntilWaiting())
        assertEquals(listOf("DONE", "OPEN"), issues().map { it.status.name })
        openPullRequest(102, "MERGED")
        // 끝낸 것으로 적기, 바퀴 닫기, 다음 바퀴.
        assertEquals(3, stepUntilWaiting())
        assertEquals("ACTIVE 2", describe())
        advanceGoals.execute()
        assertEquals(listOf(101, 102), fakes.closed)

        plan(GoalOutcome.DONE)
        assertEquals(1, stepUntilWaiting())
        assertEquals("DONE 2", describe())
        advanceGoals.execute()
        advanceGoals.execute()
        assertEquals(listOf(101, 102, 100), fakes.closed)
        assertEquals(4, tasks().size)
    }

    @Test
    @DisplayName("바퀴를 읽고 작업을 읽는 사이에 나눈 답을 저장해도 방금 나눈 것을 버리지 않는다")
    fun keepsPlanSavedWhileReading() {
        stepUntilWaiting()
        var isPlanned = false
        // 작업을 처음 읽기 바로 전에 답을 저장한다.
        val tasks: TaskRepository = mock(TaskRepository::class.java) { call ->
            if (!isPlanned) plan(GoalOutcome.ISSUES, listOf(null)).also { isPlanned = true }
            call.method.invoke(taskRepository, *call.arguments)
        }
        val chooser = GoalStepChooser(goalRepository, autoMergeRepository, tasks, taskReader, goalProgressReader, goalPlannerRegistrar, goalSpending, agentReader, ciRuns, Clock.systemUTC())
        val step: GoalStep = chooser.choose(checkNotNull(goalRepository.find(goal.id)), project, projectCatalog.getReady(project.ref))
        assertTrue(isPlanned)
        assertEquals("이슈 1", (step as? GoalStep.PublishIssue)?.issue?.title, "$step")
    }

    @Test
    @DisplayName("맡은 작업이 사람에게 물으면 답을 기다린다. 끝난 것으로 보고 다음 바퀴로 가지 않고, 멈추면 함께 취소한다")
    fun waitsForAskedTask() {
        stepUntilWaiting()
        plan(GoalOutcome.ISSUES, listOf(null))
        stepUntilWaiting()
        jdbcClient.sql("update task set status = 'ASKED' where id = ?").param(taskOf(101)).update()
        assertEquals(0, stepUntilWaiting())
        assertEquals("ACTIVE 1", describe())
        stopGoal.execute(viewer, project.id, goal.id)
        assertEquals(listOf("CANCELED"), rows("select status from task where issue_number = 101"))
    }

    @Test
    @DisplayName("기다릴 것이 나올 때까지 한 번에 이어서 하고, 멈춘 프로젝트의 것은 그대로 둔다")
    fun advancesOnlyReadyProjects() {
        jdbcClient.sql("update project set state = 'PAUSED' where id = ?").param(project.id.value).update()
        advanceGoals.execute()
        assertEquals("ACTIVE 0", describe())
        assertEquals(emptyList<String>(), fakes.published)
        jdbcClient.sql("update project set state = 'READY' where id = ?").param(project.id.value).update()
        advanceGoals.execute()
        plan(GoalOutcome.ISSUES, listOf(null, null, 2))
        advanceGoals.execute()
        assertEquals(3, rows("select id from task where kind = 'CHANGE'").size)
    }

    @Test
    @DisplayName("기준 branch의 CI가 통과해야 끝낸다. 돌고 있으면 기다리고, 실패했으면 묻고, 다시 통과하면 답하지 않아도 끝낸다")
    fun finishesOnlyWhenCiPassed() {
        stepUntilWaiting()
        plan(GoalOutcome.DONE)
        ciRuns.status = { CiStatus.RUNNING }
        assertEquals(0, stepUntilWaiting())
        // 아직 시작하지 않았을 수 있다.
        ciRuns.status = { null }
        assertEquals(0, stepUntilWaiting())
        ciRuns.status = { CiStatus.FAILED }
        stepUntilWaiting()
        assertEquals(GoalObstacle.BASE_CI.question, openQuestion())
        assertEquals("ASKING 1", describe())
        ciRuns.status = { CiStatus.PASSED }
        stepUntilWaiting()
        assertEquals("DONE 1", describe())
        assertNull(openQuestion())
    }

    @Test
    @DisplayName("CI가 없는 저장소면 잠시 기다린 뒤 끝내고, 확인하지 못한 것을 적는다")
    fun finishesWithoutCi() {
        stepUntilWaiting()
        plan(GoalOutcome.DONE)
        ciRuns.status = { null }
        assertEquals(0, stepUntilWaiting())
        jdbcClient.sql("update goal_round set planned_at = date_sub(planned_at, interval 11 minute)").update()
        stepUntilWaiting()
        assertEquals("DONE 1", describe())
        assertTrue("CI가 없어" in checkNotNull(goalRepository.find(goal.id)).note.orEmpty())
    }

    @Test
    @DisplayName("CI가 실패했을 때 끝난 것으로 한다고 답하면 끝내고, 고치라고 답하면 바퀴를 하나 더 한다")
    fun followsAnswerAboutCi() {
        stepUntilWaiting()
        plan(GoalOutcome.DONE)
        ciRuns.status = { CiStatus.FAILED }
        stepUntilWaiting()
        answer(GoalObstacle.BASE_CI.carryOn)
        stepUntilWaiting()
        assertEquals("ACTIVE 2", describe())
        plan(GoalOutcome.DONE)
        stepUntilWaiting()
        answer(GoalObstacle.FINISH)
        stepUntilWaiting()
        assertEquals("DONE 2", describe())
    }

    @Test
    @DisplayName("작업의 문제가 아닌 실패는 같은 작업을 한 번만 다시 하고, 또 실패하면 다음 바퀴에 넘긴다")
    fun retriesOutsideFailureOnce() {
        stepUntilWaiting()
        fail(100, "INTERRUPTED")
        assertEquals(1, stepUntilWaiting())
        assertEquals("QUEUED", statusOf(100))
        plan(GoalOutcome.ISSUES, listOf(null, null))
        stepUntilWaiting()
        fail(101, "PUSH_FAILED")
        assertEquals(1, stepUntilWaiting())
        assertEquals("QUEUED", statusOf(101))
        openPullRequest(102, "MERGED")
        fail(101, "PUSH_FAILED")
        stepUntilWaiting()
        assertEquals("ACTIVE 2", describe())
        assertEquals(listOf("DROPPED: 실패한 까닭", "DONE: null"), issues().map { "${it.status}: ${it.reason}" })
        // 바퀴마다 나누는 작업 하나, 이슈마다 작업 하나다.
        assertEquals(4, tasks().size)
    }

    @Test
    @DisplayName("실패한 이슈를 기다리던 것은 맡기거나 시작하지 않고, 바퀴를 닫으며 취소한다")
    fun dropsBlockedFollowers() {
        stepUntilWaiting()
        plan(GoalOutcome.ISSUES, listOf(null, 1, null))
        stepUntilWaiting()
        fail(101, "AGENT")
        assertEquals(0, stepUntilWaiting())
        openPullRequest(103, "MERGED")
        stepUntilWaiting()
        assertEquals("ACTIVE 2", describe())
        assertEquals("CANCELED", statusOf(102))
        assertEquals(listOf("DROPPED", "DROPPED", "DONE"), issues().map { it.status.name })
        assertTrue(checkNotNull(issues()[1].reason).startsWith("선행 "))
        assertNull(openQuestion())
    }

    @Test
    @DisplayName("이슈 둘을 기다리는 이슈는 둘을 모두 기다리게 맡긴다. 하나만 병합하고 다른 하나가 실패하면 맡긴 것을 취소하고 다음 바퀴로 간다")
    fun waitsForSeveralIssues() {
        stepUntilWaiting()
        plan(GoalOutcome.ISSUES, listOf(null, null, 1))
        jdbcClient.sql("update goal_issue set after_numbers = '[1, 2]' where number = 3 and goal_id = ?").param(goal.id.value).update()
        stepUntilWaiting()
        assertEquals(setOf(taskOf(101), taskOf(102)), rows("select prior_id from task_prior where task_id = '${taskOf(103)}'").toSet())
        openPullRequest(101, "MERGED")
        stepUntilWaiting()
        assertEquals(listOf("DONE", "RUNNING", "RUNNING"), goalProgressReader.read(read()).map { it.state.name })
        fail(102, "AGENT")
        assertEquals("BLOCKED", goalProgressReader.read(read()).last().state.name)
        stepUntilWaiting()
        assertEquals("ACTIVE 2 CANCELED", "${describe()} ${statusOf(103)}")
        assertEquals(listOf("DONE", "DROPPED", "DROPPED"), issues().map { it.status.name })
    }

    @Test
    @DisplayName("두 바퀴 동안 병합한 것이 없으면 묻고, 계속하라고 하면 한 바퀴를 더 하고 또 묻는다")
    fun asksWhenStuck() {
        stepUntilWaiting()
        fail(100, "AGENT")
        stepUntilWaiting()
        assertEquals("ACTIVE 2", describe())
        plan(GoalOutcome.ISSUES, listOf(null))
        stepUntilWaiting()
        // 바꿀 것이 없었던 것은 병합한 것이 아니다.
        jdbcClient.sql("update task set status = 'NO_CHANGES' where issue_number = 101").update()
        stepUntilWaiting()
        assertEquals(GoalObstacle.STUCK.question, openQuestion())
        assertEquals("ASKING 2", describe())
        assertEquals(0, stepUntilWaiting())
        assertEquals(3, tasks().size)

        answer("이렇게 해 줘: 화면부터 고친다")
        stepUntilWaiting()
        assertEquals("ACTIVE 3", describe())
        fail(100, "AGENT")
        stepUntilWaiting()
        answer(GoalObstacle.STUCK.carryOn)
        stepUntilWaiting()
        // 정한 횟수(3)를 다 썼지만, 방금 계속하라고 했으므로 다시 묻지 않는다.
        assertEquals("ACTIVE 4", describe())
        fail(100, "AGENT")
        stepUntilWaiting()
        answer(GoalObstacle.STOP)
        stepUntilWaiting()
        assertEquals("STOPPED 4", describe())
    }

    @Test
    @DisplayName("횟수를 다 쓰면 새로 실행하지 않고 묻고, 답을 받으면 처음의 값만큼 더 한다")
    fun asksAtRoundLimit() {
        repeat(3) {
            stepUntilWaiting()
            plan(GoalOutcome.ISSUES, listOf(null))
            stepUntilWaiting()
            openPullRequest(101 + it, "MERGED")
        }
        stepUntilWaiting()
        assertEquals("LIMITED 3", describe())
        assertEquals(GoalObstacle.ROUND_LIMIT.question, openQuestion())
        assertEquals(0, stepUntilWaiting())
        answer(GoalObstacle.ROUND_LIMIT.carryOn)
        stepUntilWaiting()
        assertEquals("ACTIVE 4", describe())
        assertEquals(6, read().limits.rounds)
    }

    @Test
    @DisplayName("비용의 상한에 닿으면 실행 중인 것이 끝난 뒤에 묻고, 답을 받으면 늘린다")
    fun asksAtBudget() {
        stepUntilWaiting()
        plan(GoalOutcome.ISSUES, listOf(null, null))
        stepUntilWaiting()
        fakes.spentUsd = BigDecimal(31)
        jdbcClient.sql("update task set status = 'RUNNING' where issue_number = 101").update()
        assertEquals(0, stepUntilWaiting())
        openPullRequest(101, "MERGED")
        stepUntilWaiting()
        assertEquals("LIMITED 1", describe())
        assertEquals("QUEUED", statusOf(102))
        answer(GoalObstacle.BUDGET.carryOn)
        stepUntilWaiting()
        assertEquals("ACTIVE 1", describe())
        // 쓴 것에서부터 처음의 값만큼 는다.
        assertEquals(0, BigDecimal(61).compareTo(read().limits.budgetUsd))
    }

    @Test
    @DisplayName("이슈의 수가 상한에 닿으면 더 만들지 않고 묻는다")
    fun asksAtIssueLimit() {
        stepUntilWaiting()
        plan(GoalOutcome.ISSUES, List(5) { null })
        stepUntilWaiting()
        assertEquals("LIMITED 1", describe())
        assertEquals(5, fakes.published.size)
        answer(GoalObstacle.ISSUE_LIMIT.carryOn)
        stepUntilWaiting()
        assertEquals(6, fakes.published.size)
        assertEquals(6, tasks().size)
    }

    @Test
    @DisplayName("기준 branch가 바뀌면 묻고, 되돌리면 이어 가고, 계속하라고 하면 하던 것을 취소하고 새 branch에서 다시 나눈다")
    fun asksWhenBaseBranchChanged() {
        stepUntilWaiting()
        plan(GoalOutcome.ISSUES, listOf(null))
        stepUntilWaiting()
        val before: String = rows("select active_revision_id from project where id = '${project.id.value}'").single()
        val after: String = testProjects.addRevision(project, baseBranch = "develop").id.value
        fun use(revision: String) = jdbcClient.sql("update project set active_revision_id = ? where id = ?").params(revision, project.id.value).update()

        use(after)
        stepUntilWaiting()
        assertEquals(GoalObstacle.BASE_BRANCH.question, openQuestion())
        use(before)
        stepUntilWaiting()
        assertEquals("ACTIVE 1", describe())
        use(after)
        stepUntilWaiting()
        answer(GoalObstacle.BASE_BRANCH.carryOn)
        stepUntilWaiting()
        assertEquals("ACTIVE 2", describe())
        assertEquals("CANCELED", statusOf(101))
        assertEquals("develop", rows("select base_branch from task where kind = 'PLAN' order by created_at desc limit 1").single())
    }

    @Test
    @DisplayName("사람이 볼 PR만 남으면 까닭을 모아 한 번 묻고, 병합하면 답하지 않아도 이어 간다")
    fun asksOnceForPerson() {
        stepUntilWaiting()
        plan(GoalOutcome.ISSUES, listOf(null, 1, null))
        stepUntilWaiting()
        openPullRequest(101, "OPEN")
        hold(101, "보호 경로의 파일을 변경했습니다: `a.sql`")
        // 아직 서버가 하는 것이 있다.
        assertEquals(0, stepUntilWaiting())
        openPullRequest(103, "OPEN")
        jdbcClient.sql("update task set status = 'FAILED', failure_reason = '이유', failure_cause = 'AGENT' where issue_number = 103").update()
        assertEquals(1, stepUntilWaiting())
        assertEquals(GoalObstacle.PERSON.question, openQuestion())
        repeat(3) { advanceGoals.execute() }
        assertEquals(1, questions.findAll(goal.id).size)

        merge(101)
        merge(103)
        stepUntilWaiting()
        // 기다리던 102가 시작할 수 있다.
        assertEquals("ACTIVE 1", describe())
        assertNull(openQuestion())
        assertEquals("QUEUED", statusOf(102))
    }

    @Test
    @DisplayName("자동 병합이 멈췄으면 열린 PR을 병합하라고 하지 않고 멈춘 까닭부터 풀라고 한다. 이미 물었으면 새로 묻지 않고 그 질문의 글을 고친다")
    fun asksToFixBaseWhenHalted() {
        fun asked(): Pair<String, String> = jdbcClient.sql("select background, reason from inquiry where status = 'OPEN'").query { row, _ -> row.getString(1) to row.getString(2) }.single()
        stepUntilWaiting()
        plan(GoalOutcome.ISSUES, listOf(null))
        stepUntilWaiting()
        openPullRequest(101, "OPEN")
        hold(101, "직접 확인해야 합니다.")
        assertEquals(1, stepUntilWaiting())
        assertEquals(GoalObstacle.PERSON.reason, asked().second)
        val reason = "PR #9 병합 후 기준 브랜치의 CI가 실패했습니다. 문제를 수정하거나 롤백한 뒤 다시 켜 주세요."
        jdbcClient.sql("update project_auto_merge set mode = 'REVIEW', halted_reason = ?").param(reason).update()
        assertEquals(0, stepUntilWaiting())
        assertTrue(reason in asked().first, asked().first)
        assertEquals(GoalObstacle.HALTED, asked().second)
        assertEquals("null", rows("select coalesce(recommended, 'null') from inquiry where status = 'OPEN'").single())
        jdbcClient.sql("update project_auto_merge set halted_reason = concat(halted_reason, ' 롤백 PR: #10')").update()
        assertEquals(0, stepUntilWaiting())
        assertTrue("롤백 PR: #10" in asked().first, asked().first)

        jdbcClient.sql("update project_auto_merge set mode = 'MERGE', halted_reason = null").update()
        assertEquals(0, stepUntilWaiting())
        assertEquals(GoalObstacle.PERSON.reason, asked().second)
        assertEquals(1, questions.findAll(goal.id).size)
        merge(101)
        stepUntilWaiting()
        assertNull(openQuestion())
    }

    @Test
    @DisplayName("취소한 작업만 남았으면 자동 병합이 멈췄어도 그 까닭을 풀라고 하지 않는다")
    fun doesNotBlameHaltForCanceled() {
        stepUntilWaiting()
        plan(GoalOutcome.ISSUES, listOf(null))
        stepUntilWaiting()
        jdbcClient.sql("update task set status = 'CANCELED' where issue_number = 101").update()
        jdbcClient.sql("update project_auto_merge set mode = 'REVIEW', halted_reason = '멈춘 까닭'").update()
        stepUntilWaiting()
        assertEquals(GoalObstacle.PERSON.question, openQuestion())
        assertEquals(GoalObstacle.PERSON.reason, rows("select reason from inquiry where status = 'OPEN'").single())
    }

    @Test
    @DisplayName("사람이 PR을 닫거나 작업을 취소하면 다시 만들지 않고 묻는다. 계속하라고 하면 까닭을 남기고 다시 나눈다")
    fun asksWhenPersonStopped() {
        stepUntilWaiting()
        plan(GoalOutcome.ISSUES, listOf(null, null, null))
        stepUntilWaiting()
        openPullRequest(101, "CLOSED")
        jdbcClient.sql("update task set status = 'CANCELED' where issue_number = 102").update()
        openPullRequest(103, "OPEN")
        hold(103, "초안(draft) PR입니다.")
        stepUntilWaiting()
        assertEquals(GoalObstacle.PERSON.question, openQuestion())
        assertEquals(4, tasks().size)
        answer(GoalObstacle.PERSON.carryOn)
        stepUntilWaiting()
        assertEquals("ACTIVE 2", describe())
        assertEquals(
            listOf("PR을 병합하지 않고 닫았습니다(#201).", "작업을 취소했습니다.", "PR #203: 초안(draft) PR입니다. PR이 아직 열려 있어 직접 병합할 수 있습니다(#203). 같은 작업을 다시 만들지 않습니다."),
            issues().map { it.reason },
        )
        advanceGoals.execute()
        // PR이 열린 이슈는 닫지 않는다.
        assertEquals(listOf(101, 102), fakes.closed)
    }

    @Test
    @DisplayName("바꿀 것이 없는지 확인하지 못한 이슈는 끝난 것으로 보지 않는다. 뒤의 이슈를 시작하지 않고 까닭과 함께 다음 바퀴로 넘긴다. 되풀이되면 묻는다")
    fun replansUnconfirmed() {
        fun endWithoutChanges(issue: Int, result: String) = jdbcClient.sql("update task set status = 'NO_CHANGES', no_change_result = ?, no_change_note = '근거가 없습니다.', no_change_reason = '이미 있다' where id = ?").params(result, taskOf(issue)).update()
        stepUntilWaiting()
        plan(GoalOutcome.ISSUES, listOf(null, 1))
        stepUntilWaiting()
        endWithoutChanges(101, "UNCONFIRMED")
        stepUntilWaiting()

        assertNull(openQuestion())
        assertEquals("ACTIVE 2", describe())
        assertEquals("CANCELED", statusOf(102))
        assertEquals(listOf("DROPPED", "DROPPED"), issues().map { it.status.name })
        assertEquals("코드 변경 없이 끝났습니다. 정말 변경할 내용이 없는지 확인하지 못했습니다. 근거가 없습니다.\n에이전트가 설명한 이유: 이미 있다", issues()[0].reason)
        assertTrue(checkNotNull(issues()[1].reason).startsWith("선행 "))

        plan(GoalOutcome.ISSUES, listOf(null, 1))
        stepUntilWaiting()
        endWithoutChanges(103, "EXPLAINED")
        stepUntilWaiting()
        // 두 바퀴를 잇달아 병합한 것 없이 끝냈다.
        assertEquals(GoalObstacle.STUCK.question, openQuestion())
        assertTrue("이미 있다" in checkNotNull(rows("select background from inquiry order by id desc limit 1").single()))
    }

    @Test
    @DisplayName("사람이 나눈 순서와 다르게 이어 맡겼어도, 정말 기다리는 이슈가 끝나지 않았으면 기다리기만 하지 않고 다음 바퀴로 넘어간다")
    fun followsRealOrder() {
        stepUntilWaiting()
        plan(GoalOutcome.ISSUES, listOf(null, null))
        stepUntilWaiting()
        // 앞의 이슈가 뒤의 이슈를 기다린다.
        jdbcClient.sql("update task set status = 'NO_CHANGES', no_change_result = 'UNCONFIRMED', no_change_note = '근거가 없습니다.' where id = ?").param(taskOf(102)).update()
        jdbcClient.sql("insert into task_prior (prior_id, task_id) values (?, ?)").params(taskOf(102), taskOf(101)).update()
        assertEquals(listOf("BLOCKED", "FAILED"), goalProgressReader.read(read()).map { it.state.name })
        stepUntilWaiting()
        assertEquals("ACTIVE 2 CANCELED", "${describe()} ${statusOf(101)}")
    }

    @Test
    @DisplayName("기다리던 작업 하나의 이슈를 사람이 따로 다시 맡겨 실패했으면, 그것을 빼고 보지 않고 막힌 것으로 보아 다음 바퀴로 간다")
    fun blocksWhenResubmittedPriorFails() {
        stepUntilWaiting()
        plan(GoalOutcome.ISSUES, listOf(null, null, 1))
        jdbcClient.sql("update goal_issue set after_numbers = '[1, 2]' where number = 3 and goal_id = ?").param(goal.id.value).update()
        stepUntilWaiting()
        openPullRequest(101, "MERGED")
        openPullRequest(102, "CLOSED")
        testProjects.insertTask(project, "FAILED", issue = 102)
        assertEquals(listOf("DONE", "FAILED", "BLOCKED"), goalProgressReader.read(read()).map { it.state.name })
        stepUntilWaiting()
        assertEquals("ACTIVE 2 CANCELED", "${describe()} ${statusOf(103)}")
    }

    @Test
    @DisplayName("기다리는 PR은 그대로 병합될 것이면, 그 이슈에 따로 맡긴 작업이 실패하거나 앞의 바퀴에서 뺀 이슈여도 뒤의 작업을 버리지 않는다")
    fun keepsWaitingForLivePrior() {
        stepUntilWaiting()
        plan(GoalOutcome.ISSUES, listOf(null, 1))
        stepUntilWaiting()
        fun progress(): String = goalProgressReader.read(read()).last().let { "${it.state} ${it.reason}" }
        val first: String = taskOf(101)
        openPullRequest(101, "OPEN")
        listOf("FAILED", "CANCELED").forEach { status ->
            testProjects.insertTask(project, status, issue = 101)
            assertEquals("RUNNING null", progress(), status)
        }
        stepUntilWaiting()
        assertEquals("ACTIVE 1 QUEUED", "${describe()} ${statusOf(102)}")
        // 따로 맡긴 작업의 PR만 사람을 기다린다.
        testProjects.insertTask(project, "QUEUED", issue = 101)
        openPullRequest(101, "OPEN", number = 301)
        hold(101, "초안(draft) PR입니다.")
        assertEquals("RUNNING null", progress())

        jdbcClient.sql("delete from auto_merge").update()
        jdbcClient.sql("delete from pull_request where task_id <> ?").param(first).update()
        jdbcClient.sql("delete from task where issue_number = 101 and id <> ?").param(first).update()
        listOf("WITHDRAWN", "DROPPED").forEach { status ->
            jdbcClient.sql("update goal_issue set status = ?, reason = '직접 확인해야 합니다.' where number = 1").param(status).update()
            assertEquals("RUNNING null", progress(), status)
        }
        hold(101, "초안(draft) PR입니다.")
        assertEquals("PERSON 선행 작업의 PR #201: 초안(draft) PR입니다.", progress())
    }

    @Test
    @DisplayName("목표의 PR만 병합하는데 목표 밖의 PR을 기다리면, 리뷰를 마쳐 넘겼을 때 직접 병합하라고 묻는다. PR을 리뷰하지 않는 프로젝트면 바로 묻는다")
    fun asksToMergeOutsidePullRequest() {
        stepUntilWaiting()
        plan(GoalOutcome.ISSUES, listOf(null))
        stepUntilWaiting()
        val outside: String = testProjects.insertTask(project, "QUEUED", issue = 7)
        openPullRequest(7, "OPEN")
        jdbcClient.sql("insert into task_prior (prior_id, task_id) values (?, ?)").params(outside, taskOf(101)).update()
        assertEquals("RUNNING null", goalProgressReader.read(read()).last().let { "${it.state} ${it.reason}" })
        jdbcClient.sql("update project_auto_merge set mode = 'OFF'").update()
        assertEquals("PERSON 선행 작업의 PR #107: ADE가 PR을 리뷰하거나 병합하지 않는 프로젝트라 직접 병합해야 합니다.", goalProgressReader.read(read()).last().let { "${it.state} ${it.reason}" })
        jdbcClient.sql("update project_auto_merge set mode = 'MERGE', goal_only = true").update()
        assertEquals("RUNNING null", goalProgressReader.read(read()).last().let { "${it.state} ${it.reason}" })
        hold(7, "병합 가능하다고 판정했습니다. 병합은 직접 진행해야 합니다.")
        assertEquals("PERSON 선행 작업의 PR #107: 병합 가능하다고 판정했습니다. 병합은 직접 진행해야 합니다.", goalProgressReader.read(read()).last().let { "${it.state} ${it.reason}" })
        stepUntilWaiting()
        assertEquals(GoalObstacle.PERSON.question, openQuestion())
    }

    @Test
    @DisplayName("이슈는 끝났는데 작업이 기다리는 것이 멈췄거나 사람을 기다리면, 끝없이 기다리지 않고 묻는다. 아직 하고 있으면 기다린다")
    fun asksWhenPriorNeverEnds() {
        stepUntilWaiting()
        plan(GoalOutcome.ISSUES, listOf(null, 1))
        stepUntilWaiting()
        fun progress(): String = goalProgressReader.read(read()).last().let { "${it.state} ${it.reason}" }
        // 사람이 101을 따로 맡긴 것이 먼저 병합됐다. 102는 첫 작업을 기다린다.
        val first: String = taskOf(101)
        openPullRequest(101, "OPEN")
        testProjects.insertTask(project, "QUEUED", issue = 101)
        jdbcClient.sql("update pull_request set pr_number = 301 where task_id = ?").param(first).update()
        openPullRequest(101, "MERGED")
        assertEquals("RUNNING null", progress())
        jdbcClient.sql("insert into auto_merge (task_id, status, head_commit, head_since, reason, policy_version, updated_at) values (?, 'HELD', 'head', now(6), '초안(draft) PR입니다.', 1, now(6))").param(first).update()
        assertEquals("PERSON 선행 작업의 PR #301: 초안(draft) PR입니다.", progress())
        jdbcClient.sql("update pull_request set state = 'CLOSED', ended_at = now(6) where task_id = ?").param(first).update()
        assertEquals("PERSON 선행 이슈 #101의 작업이 중단되어 시작하지 못합니다.", progress())
        // 사람이 이 Goal 밖의 작업을 기다리게 했어도 같다.
        val outside: String = testProjects.insertTask(project, "QUEUED", issue = 7)
        jdbcClient.sql("update task_prior set prior_id = ? where task_id = ?").params(outside, taskOf(102)).update()
        assertEquals("RUNNING null", progress())
        jdbcClient.sql("update task set status = 'FAILED' where id = ?").param(outside).update()
        stepUntilWaiting()
        assertEquals(GoalObstacle.PERSON.question, openQuestion())
        assertTrue("선행 이슈 #7의 작업이 중단되어" in checkNotNull(rows("select background from inquiry order by id desc limit 1").single()))
    }

    @Test
    @DisplayName("사이에 Goal 밖의 작업이 있어도, 맨 앞의 이슈가 사람을 기다리면 끝없이 기다리지 않고 묻는다")
    fun asksThroughOutsideTask() {
        stepUntilWaiting()
        plan(GoalOutcome.ISSUES, listOf(null, null))
        stepUntilWaiting()
        // 102는 이슈 7의 작업을 기다리고, 그것은 101의 작업을 기다린다.
        val outside: String = testProjects.insertTask(project, "QUEUED", issue = 7)
        listOf(taskOf(101) to outside, outside to taskOf(102)).forEach { (prior, task) -> jdbcClient.sql("insert into task_prior (prior_id, task_id) values (?, ?)").params(prior, task).update() }
        openPullRequest(101, "OPEN")
        assertEquals(listOf("RUNNING null", "RUNNING null"), goalProgressReader.read(read()).map { "${it.state} ${it.reason}" })
        jdbcClient.sql("insert into auto_merge (task_id, status, head_commit, head_since, reason, policy_version, updated_at) values (?, 'HELD', 'head', now(6), '초안(draft) PR입니다.', 1, now(6))").param(taskOf(101)).update()
        assertEquals("PERSON 선행 이슈 #101에 직접 확인할 사항이 있습니다.", goalProgressReader.read(read()).last().let { "${it.state} ${it.reason}" })
        stepUntilWaiting()
        assertEquals(GoalObstacle.PERSON.question, openQuestion())
    }

    @Test
    @DisplayName("사람이 이슈를 따로 다시 맡겨 나눈 이슈끼리 엇갈려 기다리거나, 같은 이슈의 나눈 작업을 기다리다 그것이 멈춰도 묻는다")
    fun asksWhenIssueWaitsForItself() {
        stepUntilWaiting()
        plan(GoalOutcome.ISSUES, listOf(null, 1))
        stepUntilWaiting()
        // 101의 PR이 열린 사이에 101을 102 뒤로 따로 맡기고, 첫 PR을 닫았다. 102는 첫 작업을 기다린다.
        val first: String = taskOf(101)
        openPullRequest(101, "OPEN")
        val again: String = testProjects.insertTask(project, "QUEUED", issue = 101)
        jdbcClient.sql("insert into task_prior (prior_id, task_id) values (?, ?)").params(taskOf(102), again).update()
        assertEquals(listOf("RUNNING", "RUNNING"), goalProgressReader.read(read()).map { it.state.name })
        jdbcClient.sql("update pull_request set state = 'CLOSED', ended_at = now(6) where task_id = ?").param(first).update()
        assertEquals(List(2) { "PERSON 선행 이슈 #101의 작업이 중단되어 시작하지 못합니다." }, goalProgressReader.read(read()).map { "${it.state} ${it.reason}" })

        // 이번에는 101 전체를 맡은 작업이 같은 이슈의 나눈 작업을 기다린다.
        val part: String = testProjects.insertTask(project, "FAILED", issue = 101)
        jdbcClient.sql("update task set status = 'QUEUED', scope = 'a', created_at = created_at - interval 1 day where id = ?").param(part).update()
        jdbcClient.sql("update task_prior set prior_id = ? where task_id = ?").params(part, again).update()
        assertEquals("RUNNING null", goalProgressReader.read(read()).first().let { "${it.state} ${it.reason}" })
        jdbcClient.sql("update task set status = 'FAILED' where id = ?").param(part).update()
        stepUntilWaiting()
        assertEquals(GoalObstacle.PERSON.question, openQuestion())
    }

    @Test
    @DisplayName("Goal의 이슈도 확인했거나, 확인하지 못한 것을 바퀴가 끝나기 전에 사람이 끝난 것으로 했으면 뒤의 이슈로 간다")
    fun passesConfirmed() {
        stepUntilWaiting()
        plan(GoalOutcome.ISSUES, listOf(null, 1))
        stepUntilWaiting()
        listOf("CONFIRMED", "UNCHECKED").forEach { result ->
            jdbcClient.sql("update task set status = 'NO_CHANGES', no_change_result = ? where id = ?").params(result, taskOf(101)).update()
            assertEquals("DONE", goalProgressReader.read(read()).first().state.name)
        }
        jdbcClient.sql("update task set no_change_result = 'EXPLAINED' where id = ?").param(taskOf(101)).update()
        assertEquals("FAILED", goalProgressReader.read(read()).first().state.name)
        acceptNoChange.execute(TaskId(taskOf(101)), viewer)
        assertEquals(1, stepUntilWaiting())
        assertEquals(listOf("DONE", "OPEN"), issues().map { it.status.name })
        assertEquals("ACTIVE 1 QUEUED", "${describe()} ${statusOf(102)}")
        assertTrue(taskRepository.findReady().any { it.id.value == taskOf(102) })
    }

    @Test
    @DisplayName("자동 병합을 정한 적이 없는 프로젝트에서 목표를 시작해도 자동 병합을 켜지 않는다")
    fun startsWithoutTurningOnAutoMerge() {
        jdbcClient.sql("delete from project_auto_merge").update()
        begin("로그인에 실패하면 이유를 보여 준다")
        assertEquals(0, jdbcClient.sql("select count(*) from project_auto_merge").query(Int::class.java).single())
        assertEquals(ReviewMode.OFF, autoMergeRepository.findPolicy(project.id).mode)
    }

    @Test
    @DisplayName("PR을 리뷰하지 않는 프로젝트거나 CI를 더 고치지 않으면 사람을 기다리는 것으로 본다. 판정만 하면 리뷰를 마칠 때까지 기다린다")
    fun waitsForPersonWithoutAutoMerge() {
        stepUntilWaiting()
        plan(GoalOutcome.ISSUES, listOf(null))
        stepUntilWaiting()
        openPullRequest(101, "OPEN")
        jdbcClient.sql("update pull_request set ci_status = 'FAILED'").update()
        assertEquals(0, stepUntilWaiting())
        jdbcClient.sql("update task set updated_at = date_sub(updated_at, interval 11 minute) where issue_number = 101").update()
        stepUntilWaiting()
        assertEquals("ASKING 1", describe())
        // 고치기 시작했다.
        jdbcClient.sql("update task set status = 'QUEUED' where issue_number = 101").update()
        stepUntilWaiting()
        assertEquals("ACTIVE 1", describe())
        jdbcClient.sql("update task set status = 'PR_OPENED', updated_at = now(6) where issue_number = 101").update()
        jdbcClient.sql("update pull_request set ci_status = 'PASSED'").update()
        jdbcClient.sql("update project_auto_merge set mode = 'REVIEW'").update()
        stepUntilWaiting()
        assertEquals("ACTIVE 1", describe())
        assertFalse(view().willMerge)
        jdbcClient.sql("update project_auto_merge set mode = 'OFF'").update()
        stepUntilWaiting()
        assertEquals("ASKING 1", describe())
        assertFalse(view().willMerge)
    }

    @Test
    @DisplayName("나누는 agent가 물은 것은 답을 받을 때까지 그대로 두고, 답을 받으면 다시 나눈다")
    fun waitsForAnswerOfPlanner() {
        stepUntilWaiting()
        plan(GoalOutcome.QUESTION)
        transactionTemplate.executeWithoutResult {
            goalDesk.ask(checkNotNull(goalRepository.lock(goal.id)), GoalAsk("어느 화면인가요?", "", listOf("웹", "앱"), 1, "웹뿐입니다."))
        }
        assertEquals(0, stepUntilWaiting())
        assertEquals("어느 화면인가요?", view().question?.content?.question)
        answer("웹")
        stepUntilWaiting()
        assertEquals("ACTIVE 2", describe())
        assertEquals("PLAN QUEUED 100 goal-plan ${FakeGoalConfiguration.PLANNER}", tasks().last())
    }

    @Test
    @DisplayName("이슈를 만들지 못하거나 에이전트가 없으면 한 번 묻는다")
    fun asksWhenBlockedOutside() {
        fakes.plannerFailure = AgentRejectedException(AgentRejection.RESOURCE_NOT_REGISTERED)
        stepUntilWaiting()
        assertEquals(GoalObstacle.AGENT.question, openQuestion())
        repeat(3) { stepUntilWaiting() }
        assertEquals(1, questions.findAll(goal.id).size)
        fakes.plannerFailure = null
        stepUntilWaiting()
        assertEquals("ACTIVE 1", describe())

        plan(GoalOutcome.ISSUES, listOf(null))
        fakes.refusal = Publication.Pending
        assertEquals(0, stepUntilWaiting())
        fakes.refusal = Publication.Refused("410 Issues are disabled")
        jdbcClient.sql("update goal_issue set issue_refusals = 3").update()
        stepUntilWaiting()
        assertEquals(GoalObstacle.PUBLICATION.question, openQuestion())
        assertEquals(0, stepUntilWaiting())
        fakes.refusal = null
        answer(GoalObstacle.PUBLICATION.carryOn)
        stepUntilWaiting()
        assertEquals("QUEUED", statusOf(101))
    }

    @Test
    @DisplayName("맡은 에이전트에서 도구를 빼 실패했으면 다시 시키거나 이슈를 버리기 전에 묻고, 도구를 되돌리면 그 작업을 이어 간다")
    fun asksWhenAuthorLosesTools() {
        stepUntilWaiting()
        plan(GoalOutcome.ISSUES, listOf(null))
        stepUntilWaiting()
        registerAgent.execute(testAgent(name = AUTHOR, allowedTools = listOf("Read")))
        fail(101, "RESOURCE_SETTING")
        stepUntilWaiting()
        assertEquals(GoalObstacle.AGENT.question, openQuestion())
        assertEquals("FAILED OPEN", "${statusOf(101)} ${issues().single().status}")

        registerAgent.execute(testAgent(name = AUTHOR))
        stepUntilWaiting()
        assertEquals("ACTIVE 1", describe())
        assertEquals("QUEUED", statusOf(101))
    }

    @Test
    @DisplayName("사람이 나눈 이슈를 먼저 맡겼으면 그 작업을 삼고 새로 만들지 않는다")
    fun adoptsTaskOfPerson() {
        stepUntilWaiting()
        plan(GoalOutcome.ISSUES, listOf(null))
        assertTrue(goalAdvancer.advance(goal.id))
        val task: String = testProjects.insertTask(project, "QUEUED", issue = 101)
        assertEquals(1, stepUntilWaiting())
        assertEquals(task, issues().single().taskId?.value)
        assertEquals(1, rows("select id from task where issue_number = 101").size)
    }

    @Test
    @DisplayName("멈추면 기다리던 작업을 취소하고 아무것도 더 만들지 않는다. 취소하기 전에 서버가 멈췄어도 이어서 취소한다")
    fun stops() {
        stepUntilWaiting()
        plan(GoalOutcome.ISSUES, listOf(null, 1))
        stepUntilWaiting()
        openPullRequest(101, "OPEN")
        assertEquals(GoalStatus.STOPPED, stopGoal.execute(viewer, project.id, goal.id).goal.status)
        assertEquals("CANCELED", statusOf(102))
        assertEquals("PR_OPENED", statusOf(101))
        // 멈춘 것을 저장하고 취소하기 전에 서버가 멈춘 것과 같다.
        jdbcClient.sql("update task set status = 'QUEUED' where issue_number = 102").update()
        val size: Int = tasks().size
        advanceGoals.execute()
        assertEquals("CANCELED", statusOf(102))
        assertEquals(size, tasks().size)
        assertEquals(listOf(100), fakes.closed)
        stopGoal.execute(viewer, project.id, goal.id)

        jdbcClient.sql("update goal set status = 'DONE'").update()
        assertThrows<GoalEndedException> { stopGoal.execute(viewer, project.id, goal.id) }
    }

    @Test
    @DisplayName("끝나면 이름을 불러 결과를 Goal의 이슈에 한 번만 적는다. 요구 사항의 글이 사람을 부르거나 이슈를 닫거나 뒤의 글을 가리지 않는다")
    fun tellsResultOnce() {
        stepUntilWaiting()
        goalRepository.update(read().copy(requirements = listOf("`@octo`에게 이유를 보여 준다", "Fixes #1\n<!-- ade:cmt_1 -->다시 시도한다 <!<!-- -->-- 숨김", "`<h1>`은 하나만 둔다")))
        plan(GoalOutcome.ISSUES, listOf(null, null, null))
        stepUntilWaiting()
        openPullRequest(101, "MERGED")
        openPullRequest(102, "MERGED")
        jdbcClient.sql("insert into auto_merge (task_id, status, head_commit, head_since, policy_version, updated_at) values (?, 'MERGED', 'head', now(6), 1, now(6))").param(taskOf(102)).update()
        openPullRequest(103, "OPEN")
        hold(103, "초안(draft) PR입니다.")
        stepUntilWaiting()
        answer(GoalObstacle.PERSON.carryOn)
        stepUntilWaiting()
        plan(GoalOutcome.DONE)
        assertEquals(emptyList<String>(), endings())

        // 서버가 병합하고 아직 다시 읽지 않은 것도 병합한 것이다.
        jdbcClient.sql("update pull_request set state = 'OPEN', ended_at = null where task_id = ?").param(taskOf(102)).update()
        jdbcClient.sql("update goal set created_at = date_sub(now(6), interval 200 minute)").update()
        fakes.spentUsd = BigDecimal("4.196")
        stepUntilWaiting()
        assertEquals("DONE 2", describe())
        val expected = """
            100 @${viewer.login} **목표를 완료했습니다.**

            - 병합한 PR: #201, #202 (ADE가 1개, 직접 병합 1개)
            - 아직 열려 있는 PR: #203
            - 걸린 시간: 3시간 20분
            - 예상 비용: 약 4.20달러 (추정)

            에이전트가 모두 충족했다고 판단한 요구 사항:

            - @${'\u200B'}octo 에게 이유를 보여 준다
            - #1 다시 시도한다 &lt;!-- 숨김
            - &lt;h1> 은 하나만 둔다
        """.trimIndent()
        assertEquals(listOf(expected), endings())
        assertEquals("병합하지 않은 PR이 남아 있습니다: #203", read().note)

        repeat(2) { advanceGoals.execute() }
        assertThrows<GoalEndedException> { finish() }
        assertEquals(1, endings().size)
    }

    @Test
    @DisplayName("병합을 시킨 PR과 닫은 PR은 열린 PR과 나누어 적고, 도는 작업이 있으면 비용은 많아야 그만큼이라고 적는다")
    fun tellsUnfinishedPullRequests() {
        stepUntilWaiting()
        plan(GoalOutcome.ISSUES, listOf(null, null))
        stepUntilWaiting()
        openPullRequest(101, "OPEN")
        jdbcClient.sql("insert into auto_merge (task_id, status, head_commit, head_since, policy_version, updated_at) values (?, 'MERGING', 'head', now(6), 1, now(6))").param(taskOf(101)).update()
        openPullRequest(102, "CLOSED")
        jdbcClient.sql("update task set status = 'QUEUED' where issue_number = 101").update()
        fakes.spentUsd = BigDecimal(10)
        finish()
        val text: String = endings().single()
        assertTrue("- 병합 중인 PR: #201\n- 병합하지 않고 닫은 PR: #202\n" in text, text)
        assertTrue("- 예상 비용: 최대 약 10.00달러 (추정)" in text, text)
        assertNull(read().note)
    }

    @Test
    @DisplayName("사람이 끝난 것으로 한다고 답해 끝나도 알린다. 확인하지 못한 것을 적고, 없는 것은 적지 않는다")
    fun tellsWhenPersonFinishes() {
        stepUntilWaiting()
        plan(GoalOutcome.DONE)
        ciRuns.status = { CiStatus.FAILED }
        stepUntilWaiting()
        answer(GoalObstacle.FINISH)
        stepUntilWaiting()
        assertEquals(listOf("100 @${viewer.login} **목표를 완료했습니다.** 기준 브랜치의 CI가 통과했는지 확인하지 못했지만, 담당자가 완료로 처리했습니다.\n\n- 걸린 시간: 1분 미만"), endings())
    }

    @Test
    @DisplayName("사람이 멈춘 것은 화면에서 멈췄든 답으로 멈췄든 끝났다고 알리지 않는다")
    fun staysSilentWhenStopped() {
        stepUntilWaiting()
        stopGoal.execute(viewer, project.id, goal.id)
        goal = begin("화면에 이유를 보여 준다")
        stepUntilWaiting()
        plan(GoalOutcome.DONE)
        ciRuns.status = { CiStatus.FAILED }
        stepUntilWaiting()
        answer(GoalObstacle.STOP)
        stepUntilWaiting()
        assertEquals("STOPPED 1", describe())
        assertEquals(listOf("STOPPED", "STOPPED"), rows("select status from goal"))
        assertEquals(emptyList<String>(), endings())
    }

    @Test
    @DisplayName("끝낸 것을 저장하지 못하면 알릴 댓글도 남지 않고, 다시 끝낼 때 하나만 적는다")
    fun tellsNothingWhenRolledBack() {
        stepUntilWaiting()
        assertThrows<IllegalStateException> {
            transactionTemplate.executeWithoutResult {
                finish()
                assertEquals(1, endings().size)
                error("저장하지 못했다")
            }
        }
        assertEquals("ACTIVE 1", describe())
        assertEquals(emptyList<String>(), endings())
        plan(GoalOutcome.DONE)
        stepUntilWaiting()
        assertEquals("DONE 1", describe())
        assertEquals(1, endings().size)
    }

    @Test
    @DisplayName("화면에 보여 줄 것을 읽는다")
    fun reads() {
        stepUntilWaiting()
        plan(GoalOutcome.ISSUES, listOf(null, 1))
        stepUntilWaiting()
        openPullRequest(101, "OPEN")
        fakes.spentUsd = BigDecimal("1.5")
        val view: GoalView = view()
        assertEquals(listOf(TaskStage.ENDED), view.rounds.map { it.plan.stage })
        assertEquals(listOf("REVIEW https://github.com/octo/sample/pull/201", "WAITING null"), view.issues.map { "${it.task?.stage} ${it.task?.task?.prUrl}" })
        assertEquals(BigDecimal("1.5"), view.spentUsd)
        assertTrue(view.willMerge)
    }

    private fun begin(instruction: String): Goal = startGoal.execute(viewer, project.id, SubmissionKey(UUID.randomUUID().toString()), instruction).goal

    // 옮긴 걸음의 수.
    private fun stepUntilWaiting(): Int {
        var steps = 0
        while (goalAdvancer.advance(goal.id)) check(++steps < 30) { "끝없이 옮긴다: ${describe()}" }
        return steps
    }

    private fun read(): Goal = checkNotNull(goalRepository.find(goal.id))

    private fun view(): GoalView = getGoal.execute(viewer, project.id, goal.id)

    private fun describe(): String = read().let { "${it.status} ${it.round}" }

    private fun issues(): List<GoalIssue> = goalRepository.findIssues(goal.id)

    private fun openQuestion(): String? = questions.findAll(goal.id).lastOrNull { it.isOpen }?.question

    private fun finish() = transactionTemplate.executeWithoutResult { goalFinisher.finish(checkNotNull(goalRepository.lock(goal.id)), remark = null) }

    // 끝났다고 알리는 댓글. 앞은 이슈의 번호다.
    private fun endings(): List<String> = rows("select concat(issue_number, ' ', body) from reply where body like '%목표를 완료했습니다%'")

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

    // PR의 번호는 따로 적지 않으면 이슈의 번호에 100을 더한 것이다.
    private fun openPullRequest(issue: Int, state: String, number: Int = issue + 100) {
        val task: String = taskOf(issue)
        jdbcClient.sql("update task set status = 'PR_OPENED', pr_url = ?, updated_at = now(6) where id = ?").params("https://github.com/octo/sample/pull/$number", task).update()
        jdbcClient.sql("insert into pull_request (task_id, pr_number, state, head_commit, conflicted, person_commits, opened_at, ended_at) values (?, ?, ?, 'head', false, 0, now(6), if(? = 'OPEN', null, now(6)))").params(task, number, state, state).update()
    }

    private fun merge(issue: Int) {
        jdbcClient.sql("update pull_request set state = 'MERGED', ended_at = now(6) where task_id = ?").param(taskOf(issue)).update()
    }

    private fun hold(issue: Int, reason: String) {
        jdbcClient.sql("insert into auto_merge (task_id, status, head_commit, head_since, reason, policy_version, updated_at) values (?, 'HELD', 'head', now(6), ?, 1, now(6))").params(taskOf(issue), reason).update()
    }

    private fun taskOf(issue: Int): String = rows("select id from task where issue_number = $issue order by created_at desc limit 1").single()

    private fun statusOf(issue: Int): String = rows("select status from task where issue_number = $issue order by created_at desc limit 1").single()

    private fun tasks(): List<String> = rows("select concat(kind, ' ', status, ' ', issue_number, ' ', scope, ' ', agent_name) from task order by created_at")

    private fun rows(sql: String): List<String> = jdbcClient.sql(sql).query(String::class.java).list().filterNotNull()

    companion object {
        private const val AUTHOR = "goal-author"
    }
}
