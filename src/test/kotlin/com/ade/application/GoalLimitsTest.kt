package com.ade.application

import com.ade.FakeAgentRunner
import com.ade.FakeCiRuns
import com.ade.FakeGoalConfiguration
import com.ade.FakeRepositorySnapshots
import com.ade.FakeWorkerConfiguration
import com.ade.MySqlTestConfiguration
import com.ade.TestGoals
import com.ade.TestLogin
import com.ade.TestProjects
import com.ade.WithoutSubscription
import com.ade.domain.AgentOutcome
import com.ade.domain.AgentResult
import com.ade.domain.CiStatus
import com.ade.domain.Goal
import com.ade.domain.GoalAdvancer
import com.ade.domain.GoalAsk
import com.ade.domain.GoalDesk
import com.ade.domain.GoalIssue
import com.ade.domain.GoalIssueStatus
import com.ade.domain.GoalObstacle
import com.ade.domain.GoalOutcome
import com.ade.domain.GoalPlanTerms
import com.ade.domain.GoalQuestions
import com.ade.domain.GoalRound
import com.ade.domain.Project
import com.ade.domain.SettingsRejectedException
import com.ade.domain.SubmissionKey
import com.ade.domain.TaskClaimer
import com.ade.domain.TaskId
import com.ade.domain.TaskKind
import com.ade.domain.TaskWait
import com.ade.domain.UnavailableReason
import com.ade.domain.Viewer
import com.ade.storage.GoalRepository
import com.ade.storage.TaskRepository
import com.ade.testAgent
import java.math.BigDecimal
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
import org.junit.jupiter.api.extension.ExtendWith
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.transaction.support.TransactionTemplate

// Goal이 같은 것을 되풀이해 묻거나, 아무에게도 묻지 않은 채 멈추거나, 멈춘 뒤에도 일하거나, 끝나지 않았는데 끝났다고 하지 않는지. 둘레의 가짜는 AdvanceGoalsTest와 같다.
@Tag("db")
@Import(MySqlTestConfiguration::class, FakeWorkerConfiguration::class, TestProjects::class, TestLogin::class, TestGoals::class, FakeGoalConfiguration::class)
@SpringBootTest(properties = ["ade.mode=app", "ade.app.operator-id=7", "ade.worker.enabled=true", "ade.worker.initial-delay=1h", "ade.default-agent=goal-author", "ade.goal.max-rounds=3", "ade.goal.max-issues=4"])
class GoalLimitsTest(
    @param:Autowired private val testProjects: TestProjects,
    @param:Autowired private val testGoals: TestGoals,
    @param:Autowired private val fakes: FakeGoalConfiguration,
    @param:Autowired private val ciRuns: FakeCiRuns,
    @param:Autowired private val agentRunner: FakeAgentRunner,
    @param:Autowired private val snapshots: FakeRepositorySnapshots,
    @param:Autowired private val registerAgent: RegisterAgent,
    @param:Autowired private val startGoal: StartGoal,
    @param:Autowired private val stopGoal: StopGoal,
    @param:Autowired private val runNextTask: RunNextTask,
    @param:Autowired private val taskClaimer: TaskClaimer,
    @param:Autowired private val getTask: GetTask,
    @param:Autowired private val goalAdvancer: GoalAdvancer,
    @param:Autowired private val goalDesk: GoalDesk,
    @param:Autowired private val questions: GoalQuestions,
    @param:Autowired private val goalRepository: GoalRepository,
    @param:Autowired private val taskRepository: TaskRepository,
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
        listOf("submission_key", "auto_merge", "project_auto_merge", "reply", "pull_request", "task_fix", "task_attempt_check", "task_attempt_usage", "task_attempt_quota", "task_attempt", "task_prior", "task")
            .forEach { jdbcClient.sql("delete from $it").update() }
        jdbcClient.sql("update project set state = 'ARCHIVED'").update()
    }

    @BeforeEach
    fun start() {
        clean()
        fakes.reset()
        ciRuns.reset()
        agentRunner.reset()
        snapshots.reset()
        ciRuns.status = { CiStatus.PASSED }
        listOf(AUTHOR, FakeGoalConfiguration.PLANNER).forEach { registerAgent.execute(testAgent(name = it, fallback = null)) }
        project = testProjects.create(viewer)
        jdbcClient.sql("insert into project_auto_merge (project_id, enabled, reviewer, merge_method, max_files, max_lines, protected_paths, version, updated_at) values (?, true, 'merge-reviewer', 'MERGE', 10, 300, '', 1, now(6))").param(project.id.value).update()
        goal = startGoal.execute(viewer, project.id, SubmissionKey(UUID.randomUUID().toString()), "로그인에 실패하면 이유를 보여 준다").goal
    }

    @Test
    @DisplayName("본뜰 에이전트가 없어 나누는 에이전트를 만들지 못하면 조용히 멈추지 않고 묻는다")
    fun asksWithoutAuthor() {
        fakes.plannerFailure = SettingsRejectedException("코드를 쓰는 에이전트를 먼저 등록합니다.")
        goalAdvancer.advanceAll()
        assertEquals(GoalObstacle.AGENT.question, openQuestion())
        assertTrue("먼저 등록합니다" in background(), background())
    }

    @Test
    @DisplayName("사람이 볼 PR의 병합 상태가 잠시 바뀌어도 같은 것을 다시 묻지 않는다")
    fun doesNotRepeatWhileMergeStateMoves() {
        begin(null, 1)
        openPullRequest(101)
        merging(101, "HELD", "초안(draft) PR입니다.")
        advance()
        assertEquals(GoalObstacle.PERSON.question, openQuestion())
        repeat(3) {
            merging(101, "WAITING", "병합할 수 있는지 GitHub가 계산하고 있습니다.")
            advance()
            merging(101, "HELD", "초안(draft) PR입니다.")
            advance()
        }
        assertEquals(1, questions.findAll(goal.id).size)
        // 질문마다 Goal의 이슈에 댓글이 하나씩 달린다.
        assertEquals(1, count("reply"))

        // 사람이 댓글로 시켜 고치는 중이면 거두고, 끝나면 새로 묻는다.
        jdbcClient.sql("update task set status = 'QUEUED' where issue_number = 101").update()
        advance()
        assertNull(openQuestion())
        assertEquals("ACTIVE 1", describe())
    }

    @Test
    @DisplayName("기준 branch의 CI를 다시 돌려 또 실패해도 한 번만 묻고, 통과하면 답하지 않아도 끝낸다")
    fun asksOnceAboutCi() {
        advance()
        plan(GoalOutcome.DONE)
        repeat(3) {
            ciRuns.status = { CiStatus.FAILED }
            advance()
            ciRuns.status = { CiStatus.RUNNING }
            advance()
        }
        assertEquals(1, questions.findAll(goal.id).size)
        ciRuns.status = { CiStatus.PASSED }
        advance()
        assertEquals("DONE 1", describe())
    }

    @Test
    @DisplayName("기준 branch의 CI를 읽을 권한이 없으면 조용히 멈추지 않고 묻고, 권한을 고치면 답하지 않아도 끝낸다")
    fun asksWhenCiIsUnreadable() {
        advance()
        plan(GoalOutcome.DONE)
        ciRuns.status = { throw IllegalStateException("status=403, body=Resource not accessible by integration") }
        repeat(2) { goalAdvancer.advanceAll() }
        assertEquals(GoalObstacle.BASE_CI.question, openQuestion())
        assertEquals(1, questions.findAll(goal.id).size)
        ciRuns.status = { CiStatus.PASSED }
        advance()
        assertEquals("DONE 1", describe())
    }

    @Test
    @DisplayName("PR 하나를 병합하고 답하면 그 답을 따른다. 남은 PR 때문에 같은 것을 다시 묻지 않는다")
    fun keepsAnswerAfterMerge() {
        begin(null, null, null)
        listOf(101, 102, 103).forEach {
            openPullRequest(it)
            merging(it, "HELD", "초안(draft) PR입니다.")
        }
        advance()
        merge(101)
        advance()
        assertEquals(listOf(true), questions.findAll(goal.id).map { it.isOpen })
        assertEquals(GoalIssueStatus.DONE, issues().first().status)

        testGoals.answer(goal, GoalObstacle.PERSON.carryOn)
        merge(102)
        advance()
        assertEquals("ACTIVE 2", describe())
        assertEquals(1, questions.findAll(goal.id).size)
        assertEquals(listOf("DONE", "DONE", "DROPPED"), issues().map { it.status.name })
    }

    @Test
    @DisplayName("금액이 남지 않아 PR을 리뷰하거나 고치지 못하면 기다리지 않고 바로 묻고, 답을 받으면 늘린다")
    fun asksWhenMergeNeedsMoney() {
        begin(null)
        openPullRequest(101)
        merging(101, "WAITING", "이 PR이 속한 목표의 남은 예산이 부족해 리뷰할 수 없습니다.")
        fakes.spentUsd = BigDecimal(31)
        advance()
        assertEquals("LIMITED 1", describe())
        assertEquals(GoalObstacle.BUDGET.question, openQuestion())

        // 상한에 닿은 뒤에는 병합도 기다린다. 밤새 답하지 않아도 다른 것을 묻지 않는다.
        merging(101, "WAITING", "이 PR이 속한 목표가 상한에 도달해 계속 진행할지 답변을 기다립니다.", since = "4 hour")
        advance()
        // 그사이 사람이 댓글로 시킨 것을 하고 있어도 질문과 답이 사라지지 않는다.
        jdbcClient.sql("update task set status = 'RUNNING' where issue_number = 101").update()
        advance()
        assertEquals("LIMITED 1", describe())
        testGoals.answer(goal, GoalObstacle.BUDGET.carryOn)
        advance()
        assertEquals("ACTIVE 1", describe())
        assertEquals(0, BigDecimal(61).compareTo(read().limits.budgetUsd))

        // 답하자마자 오래 움직이지 않았다고 묻지 않는다.
        jdbcClient.sql("update task set status = 'PR_OPENED' where issue_number = 101").update()
        advance()
        assertEquals(1, questions.findAll(goal.id).size)
    }

    @Test
    @ExtendWith(WithoutSubscription::class)
    @DisplayName("기다리는 이유도 Goal에 남은 금액까지 줄인 상한으로 본다. 바로 실행되는 작업을 예산이 모자라다고 하지 않는다")
    fun tellsWaitWithGoalMoney() {
        begin(null)
        // 자원에 4달러가 남았다. 작업의 상한(5달러)으로는 6달러를 예약해야 하고, Goal에 남은 2달러로는 2.4달러면 된다.
        jdbcClient.sql(
            "insert into task_attempt (id, task_id, attempt_number, status, agent_name, executor, model, resource_name, billing, started_at, finished_at, charged_usd) " +
                "values ('att_spent', ?, 1, 'FAILED', 'a', 'CLAUDE_CLI', 'm', 'anthropic-key', 'API_KEY', now(6), now(6), 96)",
        ).param(goalRepository.findRounds(goal.id).first().taskId.value).update()
        fun wait(): TaskWait? = getTask.execute(TaskId(taskOf(101)), viewer).wait
        assertEquals(listOf(UnavailableReason.BUDGET), wait()?.resources?.map { it.reason })
        fakes.spentUsd = read().limits.budgetUsd - BigDecimal(2)
        assertNull(wait())
        assertEquals(0, BigDecimal("2.4").compareTo(checkNotNull(taskClaimer.claim()?.assignment?.reservation?.usd)))
    }

    @Test
    @DisplayName("앞의 PR이 병합되기를 오래 기다린 PR은 차례가 오자마자 묻지 않고, 그 뒤로도 오래 움직이지 않으면 묻는다")
    fun countsFromLastMerge() {
        begin(null, null)
        openPullRequest(101)
        openPullRequest(102)
        merging(101, "ACTIVE", "CI가 끝나기를 기다립니다.")
        merging(102, "WAITING", "먼저 병합할 PR을 기다립니다.", since = "4 hour")
        advance()
        merge(101)
        advance()
        assertNull(openQuestion())
        jdbcClient.sql("update pull_request set ended_at = date_sub(ended_at, interval 4 hour) where state = 'MERGED'").update()
        advance()
        assertEquals(GoalObstacle.PERSON.question, openQuestion())
    }

    @Test
    @DisplayName("CI가 막 실패한 것을 고치기 전에 묻지 않는다. 고치지 않기로 했으면 묻는다")
    fun waitsForCiFix() {
        begin(null)
        openPullRequest(101)
        merging(101, "WAITING", "CI가 끝나기를 기다립니다.", since = "20 minute")
        jdbcClient.sql("update pull_request set ci_status = 'FAILED'").update()
        advance()
        assertNull(openQuestion())
        merging(101, "WAITING", "CI가 실패했습니다.", since = "20 minute")
        advance()
        assertEquals(GoalObstacle.PERSON.question, openQuestion())
    }

    @Test
    @DisplayName("나누는 agent가 낸 선택지가 '취소'나 '끝난 것으로 한다'여도 Goal을 멈추거나 끝내지 않는다. 직접 쓴 '취소'는 멈춘다")
    fun followsOptionOfPlanner() {
        advance()
        listOf("취소", GoalObstacle.FINISH).forEach {
            plan(GoalOutcome.QUESTION)
            ask(listOf(it, "그대로 둔다"))
            testGoals.answer(goal, it)
            advance()
            assertTrue(describe().startsWith("ACTIVE"), describe())
        }
        plan(GoalOutcome.QUESTION)
        ask(listOf("웹", "앱"))
        testGoals.answer(goal, "취소")
        advance()
        assertTrue(describe().startsWith("STOPPED"), describe())
    }

    @Test
    @DisplayName("고른 것에 조건을 덧붙여도 고른 대로 멈추거나 끝낸다. 조건은 하지 않았다고 남긴다. 나누는 agent가 낸 '취소'에 덧붙인 것은 멈추라는 말이 아니다")
    fun followsOptionWithCondition() {
        advance()
        plan(GoalOutcome.QUESTION)
        ask(listOf("취소", "그대로 둔다"))
        testGoals.choose(goal, "취소", "안내는 남긴다")
        advance()
        assertEquals("ACTIVE 2", describe())

        goalRepository.update(read().copy(requirements = listOf("이유를 보여 준다")))
        plan(GoalOutcome.DONE)
        ciRuns.status = { CiStatus.FAILED }
        advance()
        assertEquals(GoalObstacle.BASE_CI.question, openQuestion())
        testGoals.choose(goal, GoalObstacle.FINISH, "CI는 내가 고친다")
        advance()
        assertEquals("DONE 2", describe())
        assertEquals("기준 브랜치의 CI가 통과했는지 확인하지 못했지만, 담당자가 완료로 처리했습니다. 답변에 추가로 적은 내용은 반영하지 않았습니다. 더 진행할 작업이 있으면 새 지시로 맡겨 주세요.", read().note)
    }

    @Test
    @DisplayName("멈추라고 고르고 조건을 덧붙였으면 멈추고, 조건은 하지 않았다고 남긴다")
    fun stopsWithCondition() {
        begin(null)
        fakes.spentUsd = BigDecimal(31)
        advance()
        testGoals.choose(goal, GoalObstacle.STOP, "이미 연 PR은 병합한다")
        advance()
        assertEquals("STOPPED 1 답변에 추가로 적은 내용은 반영하지 않았습니다. 더 진행할 작업이 있으면 새 지시로 맡겨 주세요.", "${describe()} ${read().note}")
        assertEquals("여기서 멈춘다\n덧붙인 말: 이미 연 PR은 병합한다", questions.findAll(goal.id).last().answer)
    }

    @Test
    @DisplayName("Goal을 멈추면 사람에게 물어 둔 작업도 취소하고 그 질문을 거둔다")
    fun stopsAskedTask() {
        begin(null)
        jdbcClient.sql("update task set status = 'ASKED' where issue_number = 101").update()
        stopGoal.execute(viewer, project.id, goal.id)
        assertEquals("CANCELED", statusOf(101))
    }

    @Test
    @DisplayName("이슈의 번호를 적기 전에 사람이 맡긴 작업도 Goal의 것으로 삼아, Goal을 멈추면 함께 멈춘다")
    fun stopsAdoptedTask() {
        advance()
        plan(GoalOutcome.ISSUES, listOf(null))
        val task: String = testProjects.insertTask(project, "QUEUED", issue = 101)
        advance()
        assertEquals(task, issues().single().taskId?.value)
        assertEquals(goal.id, taskRepository.find(TaskId(task))?.goalId)
        stopGoal.execute(viewer, project.id, goal.id)
        assertEquals("CANCELED", statusOf(101))
    }

    @Test
    @DisplayName("병합하지 않은 PR을 둔 채 끝내면 무엇이 남았는지 적는다")
    fun tellsWhatIsLeft() {
        begin(null)
        openPullRequest(101)
        merging(101, "HELD", "초안(draft) PR입니다.")
        advance()
        testGoals.answer(goal, GoalObstacle.PERSON.carryOn)
        advance()
        plan(GoalOutcome.DONE)
        advance()
        assertEquals("DONE 2", describe())
        assertEquals("병합하지 않은 PR이 남아 있습니다: #201", read().note)
    }

    @Test
    @DisplayName("닫은 바퀴의 나누는 작업은 취소하고, 늦게 끝났으면 그 답을 쓰지 않는다")
    fun dropsPlanOfClosedRound() {
        advance()
        val before: TaskId = goalRepository.findRounds(goal.id).last().taskId
        val moved: String = testProjects.addRevision(project, agent = AUTHOR, baseBranch = "develop").id.value
        jdbcClient.sql("update project set active_revision_id = ? where id = ?").params(moved, project.id.value).update()
        agentRunner.behavior = {
            // 나누는 동안 기준 branch가 바뀌어 묻고, 답을 받아 바퀴를 닫았다.
            advance()
            testGoals.answer(goal, GoalObstacle.BASE_BRANCH.carryOn)
            advance()
            AgentResult(AgentOutcome.SUCCEEDED, finalResponse = ISSUES, failureReason = null)
        }
        assertTrue(runNextTask.execute())
        assertEquals("CANCELED", taskRepository.find(before)?.status?.name)
        assertEquals(0, issues().size)
        advance()
        assertEquals("ACTIVE 2", describe())
    }

    @Test
    @DisplayName("금액이나 횟수를 늘려 달라는 물음에 답한 것만으로는 정해 둔 요구 사항을 바꾸지 못한다")
    fun keepsRequirementsAfterMoreMoney() {
        begin(null)
        fakes.spentUsd = BigDecimal(31)
        advance()
        testGoals.answer(goal, GoalObstacle.BUDGET.carryOn)
        advance()
        goalRepository.update(read().copy(requirements = listOf("이유를 보여 준다", "기록한다")))
        assertFalse(terms().canWriteRequirements)

        // 직접 쓴 글은 지시를 바꾼 것일 수 있다.
        fakes.spentUsd = BigDecimal(62)
        advance()
        testGoals.answer(goal, "더 쓰되 기록하는 것은 뺀다")
        advance()
        assertTrue(terms().canWriteRequirements)

        // 더 쓴다고 고르고 덧붙인 조건도 그렇다.
        jdbcClient.sql("delete from inquiry").update()
        assertFalse(terms().canWriteRequirements)
        fakes.spentUsd = BigDecimal(93)
        advance()
        testGoals.choose(goal, GoalObstacle.BUDGET.carryOn, "기록하는 것은 뺀다")
        advance()
        assertEquals("ACTIVE", describe().substringBefore(' '))
        assertTrue(terms().canWriteRequirements)
    }

    @Test
    @DisplayName("답의 형식이 틀려 바퀴를 버렸으면 다음 바퀴에 까닭을 알려 준다. 두 번 잇달아 틀리면 묻는다")
    fun tellsWhyPlanWasRefused() {
        val prompts: MutableList<String> = mutableListOf()
        agentRunner.behavior = { job ->
            prompts += job.prompt
            AgentResult(AgentOutcome.SUCCEEDED, finalResponse = """{"requirements": ["요구"], "summary": "나눴다", "outcome": "ISSUES"}""", failureReason = null)
        }
        repeat(3) {
            advance()
            runNextTask.execute()
        }
        assertEquals(2, prompts.size)
        assertFalse("읽지 못한 까닭" in prompts[0])
        assertTrue("issues는 1개부터" in prompts[1], prompts[1])
        advance()
        assertEquals(GoalObstacle.STUCK.question, openQuestion())
        assertTrue("issues는 1개부터" in background(), background())
    }

    @Test
    @DisplayName("CI를 고치는 일을 나누라고 답하면, 요구 사항을 모두 채웠어도 이슈로 낼 수 있게 요구 사항에 더하라고 알려 준다")
    fun letsPlannerFixCi() {
        advance()
        goalRepository.update(read().copy(requirements = listOf("이유를 보여 준다")))
        plan(GoalOutcome.DONE)
        ciRuns.status = { CiStatus.FAILED }
        advance()
        testGoals.answer(goal, GoalObstacle.BASE_CI.carryOn)
        advance()
        var prompt = ""
        agentRunner.behavior = { job ->
            prompt = job.prompt
            AgentResult(AgentOutcome.SUCCEEDED, finalResponse = FIX_CI, failureReason = null)
        }
        runNextTask.execute()
        assertTrue("CI가 통과하는 것을 `requirements`에 더" in prompt, prompt)
        assertEquals(listOf("이유를 보여 준다", "CI가 통과한다"), read().requirements)
        assertEquals(1, issues().size)
    }

    private fun terms(): GoalPlanTerms = GoalPlanTerms.of(read(), goalRepository.findRounds(goal.id), issues(), questions.findAll(goal.id), startedAt = Instant.now().plusSeconds(1))

    // 나눈 이슈를 모두 맡긴 데까지 간다. afters는 이슈마다 몇 번째 이슈를 기다리는지다.
    private fun begin(vararg afters: Int?) {
        advance()
        plan(GoalOutcome.ISSUES, afters.toList())
        advance()
    }

    private fun advance() {
        var steps = 0
        while (goalAdvancer.advance(goal.id)) check(++steps < 30) { "끝없이 옮긴다: ${describe()}" }
    }

    private fun ask(options: List<String>) = transactionTemplate.executeWithoutResult {
        goalDesk.ask(checkNotNull(goalRepository.lock(goal.id)), GoalAsk("어떻게 할까요?", "", options, 1, "그렇습니다."))
    }

    private fun read(): Goal = checkNotNull(goalRepository.find(goal.id))

    private fun describe(): String = read().let { "${it.status} ${it.round}" }

    private fun issues(): List<GoalIssue> = goalRepository.findIssues(goal.id)

    private fun openQuestion(): String? = questions.findAll(goal.id).lastOrNull { it.isOpen }?.question

    private fun background(): String = questions.findInquiries(goal.id).last().content.background.orEmpty()

    // 나누는 작업이 끝난 것처럼 적는다.
    private fun plan(outcome: GoalOutcome, afters: List<Int?> = emptyList()) {
        val round: GoalRound = goalRepository.findRounds(goal.id).last()
        jdbcClient.sql("update task set status = 'NO_CHANGES' where id = ?").param(round.taskId.value).update()
        afters.forEachIndexed { index, after -> testGoals.addIssue(goal, number = index + 1, after = after, issueNumber = null, round = round.number) }
        goalRepository.updateRound(round.copy(outcome = outcome, summary = "나눴다", baseCommit = "abcdef1234", plannedAt = Instant.now()))
    }

    // PR의 번호는 이슈의 번호에 100을 더한 것이다.
    private fun openPullRequest(issue: Int) {
        val task: String = taskOf(issue)
        jdbcClient.sql("update task set status = 'PR_OPENED', pr_url = ?, updated_at = now(6) where id = ?").params("https://github.com/octo/sample/pull/${issue + 100}", task).update()
        jdbcClient.sql("insert into pull_request (task_id, pr_number, state, head_commit, conflicted, person_commits, opened_at) values (?, ?, 'OPEN', 'head', false, 0, now(6))").params(task, issue + 100).update()
    }

    private fun merge(issue: Int) {
        jdbcClient.sql("update pull_request set state = 'MERGED', ended_at = now(6) where task_id = ?").param(taskOf(issue)).update()
    }

    // 자동 병합(AutoMerger)이 적은 것. since는 지금의 commit이 얼마나 오래됐는지다.
    private fun merging(issue: Int, status: String, reason: String, since: String = "0 minute") {
        jdbcClient.sql("replace into auto_merge (task_id, status, head_commit, head_since, reason, policy_version, updated_at) values (?, ?, 'head', date_sub(now(6), interval $since), ?, 1, now(6))")
            .params(taskOf(issue), status, reason).update()
    }

    private fun taskOf(issue: Int): String = taskRepository.findAll(project.ref, issue).last { it.kind == TaskKind.CHANGE }.id.value

    private fun statusOf(issue: Int): String = checkNotNull(taskRepository.find(TaskId(taskOf(issue)))).status.name

    private fun count(table: String): Int = jdbcClient.sql("select count(*) from $table").query(Int::class.java).single()

    companion object {
        private const val AUTHOR = "goal-author"
        private const val FIX_CI =
            """{"requirements": ["이유를 보여 준다", "CI가 통과한다"], "summary": "CI만 남았다", "outcome": "ISSUES",
                "findings": [{"requirement": 1, "met": true, "evidence": []}, {"requirement": 2, "met": false, "evidence": []}],
                "issues": [{"title": "CI를 고친다", "body": "본문", "doneWhen": ["검증 명령이 통과한다"]}]}"""
        private const val ISSUES =
            """{"requirements": ["이유를 보여 준다"], "summary": "나눴다", "outcome": "ISSUES", "issues": [{"title": "하나", "body": "본문", "doneWhen": ["테스트가 통과한다"]}]}"""
    }
}
