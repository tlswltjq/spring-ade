package com.ade.application

import com.ade.FakeIssueClassifier
import com.ade.FakeIssueReader
import com.ade.ProjectAppTest
import com.ade.TestGoals
import com.ade.domain.AgentOutcome
import com.ade.domain.AgentResult
import com.ade.domain.Inquiry
import com.ade.domain.InquiryChoice
import com.ade.domain.Issue
import com.ade.domain.IssueAuthor
import com.ade.domain.IssueFlowMode
import com.ade.domain.IssueLabel
import com.ade.domain.IssueTriage
import com.ade.domain.LabelChange
import com.ade.domain.OpenIssue
import com.ade.domain.PostedComment
import com.ade.domain.Project
import com.ade.domain.ProjectState
import com.ade.domain.ProjectTaskRequest
import com.ade.domain.Remark
import com.ade.domain.SubmissionKey
import com.ade.domain.TaskId
import com.ade.domain.TriageId
import com.ade.domain.TriageLimits
import com.ade.domain.TriageResult
import com.ade.domain.TriageStatus
import com.ade.storage.InquiryRepository
import com.ade.storage.IssueTriageRepository
import com.ade.storage.TaskRepository
import com.ade.testAgent
import java.time.Duration
import java.time.Instant
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CyclicBarrier
import kotlin.concurrent.thread
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.context.annotation.Import
import org.springframework.transaction.support.TransactionTemplate

// 이슈를 분류하다가 묻는 것과 `ade` 라벨의 순서가 섞이는 때를 본다. 사람의 답이나 거절을 잃지 않아야 한다.
@Import(TestGoals::class)
class AskAndAssignTest(
    @param:Autowired private val keepNeedsHumanLabels: KeepNeedsHumanLabels,
    @param:Autowired private val collectNewIssues: CollectNewIssues,
    @param:Autowired private val triageNextIssue: TriageNextIssue,
    @param:Autowired private val startAssignedIssues: StartAssignedIssues,
    @param:Autowired private val sendReplies: SendReplies,
    @param:Autowired private val answerInquiry: AnswerInquiry,
    @param:Autowired private val chooseIssueFlow: ChooseIssueFlow,
    @param:Autowired private val submitProjectTask: SubmitProjectTask,
    @param:Autowired private val archiveProject: ArchiveProject,
    @param:Autowired private val restoreProject: RestoreProject,
    @param:Autowired private val retryTask: RetryTask,
    @param:Autowired private val registerAgent: RegisterAgent,
    @param:Autowired private val classifier: FakeIssueClassifier,
    @param:Autowired private val issueReader: FakeIssueReader,
    @param:Autowired private val inquiryRepository: InquiryRepository,
    @param:Autowired private val issueTriageRepository: IssueTriageRepository,
    @param:Autowired private val taskRepository: TaskRepository,
    @param:Autowired private val transactionTemplate: TransactionTemplate,
    @param:Autowired private val limits: TriageLimits,
    @param:Autowired private val goals: TestGoals,
) : ProjectAppTest() {
    private lateinit var project: Project
    private var written = 0

    @BeforeEach
    fun turnOn() {
        clean()
        registerAgent.execute(testAgent())
        project = createProject(ProjectState.READY)
        chooseIssueFlow.execute(viewer, project.id, IssueFlowMode.TRIAGE)
        turnOnAt(Instant.now().minus(Duration.ofHours(1)))
        issueTracker.writers += WRITER
    }

    @AfterEach
    fun clean() {
        goals.clean()
        listOf("needs_human_label", "issue_assignment", "issue_triage", "project_issue_flow", "issue_title", "submission_key", "reply", "restored_task", "restoration", "auto_merge", "project_auto_merge", "pull_request", "task_prior", "task", "agent_version", "agent")
            .forEach { jdbcClient.sql("delete from $it").update() }
        classifier.reset()
        jdbcClient.sql("update resource set triage_limit_until = null").update()
        issueReader.issue = null
    }

    @Test
    @DisplayName("분류하는 사이에 프로젝트를 보관했으면, 뒤늦게 끝난 분류가 질문하지 않는다")
    fun doesNotAskOnArchivedProject() {
        open(1)
        collectNewIssues.execute()
        classifier.behavior = {
            archiveProject.execute(viewer, project.id, get(project).version)
            AgentResult(AgentOutcome.SUCCEEDED, finalResponse = NEEDS_INFO)
        }
        triageNextIssue.execute()

        assertEquals(ProjectState.ARCHIVED, get(project).state)
        assertEquals(0, openQuestions(1), "보관한 프로젝트에 답을 기다리는 질문이 남았다")
    }

    @Test
    @DisplayName("실패한 작업을 다시 시도해 작업이 시작되면 질문을 거둔다")
    fun withdrawsWhenRetried() {
        open(1)
        collectNewIssues.execute()
        startTask(1)
        val id: TaskId = taskRepository.findAll(project.ref, 1).single().id
        jdbcClient.sql("update task set status = 'FAILED', failure_reason = 'x' where id = ?").param(id.value).update()
        classifier.answer(NEEDS_INFO)
        pass()
        assertEquals(1, openQuestions(1))
        retryTask.execute(id, viewer)
        repeat(2) { pass() }

        assertEquals("QUEUED", taskRepository.find(id)?.status?.name)
        assertEquals(0, openQuestions(1), "작업이 진행 중인데 '그때까지 이 이슈의 작업은 시작하지 않고'라는 질문이 열려 있다")
        assertFalse("needs-human" in labelsOf(1))
    }

    @Test
    @DisplayName("첫 질문에 하지 말라고 답했으면, 두 번째 질문을 거둔 뒤에도 먼저 붙인 `ade` 라벨로 작업을 시작하지 않는다")
    fun remembersRefusalAcrossRounds() {
        askWithEarlyLabel()
        answer(1, REFUSAL)
        classifier.answer(NEEDS_INFO)
        pass()
        assertEquals(2, questionsOf(1).size)
        // 두 번째 질문을 기다리는 사이에 이슈를 닫았다가 다시 열었다.
        val closed: OpenIssue = checkNotNull(issueTracker.open.remove(1))
        pass()
        issueTracker.add(closed)
        classifier.answer(OUT_OF_SCOPE)
        repeat(3) { pass() }

        assertTrue(comments.written.any { "`ade` 라벨을 새로 붙여 주세요." in it }, "분류 결과의 댓글은 라벨을 새로 붙이라고 했다")
        assertEquals(0, tasks(1), comments.written.takeLast(2).joinToString("\n---\n"))
    }

    @Test
    @DisplayName("하지 말라고 답했으면, 모델의 장애로 다시 분류하지 못하는 동안 작업을 시작하지 않는다")
    fun keepsRefusalOnTimeout() {
        askWithEarlyLabel()
        answer(1, REFUSAL)
        classifier.behavior = { AgentResult(AgentOutcome.FAILED, failureReason = "API Error: 529") }
        pass()
        assertEquals(TriageStatus.WAITING, triageOf(1).status)
        startAssignedIssues.execute()

        assertEquals(0, tasks(1), "사람이 '$REFUSAL'라고 답했는데 작업을 시작했다")
    }

    @Test
    @DisplayName("답한 뒤 다시 분류하기 전에 닫았다가 한참 뒤에 다시 열면, 새로 분류하기를 기다린 뒤에 시작한다")
    fun waitsAgainAfterLateReopening() {
        askWithEarlyLabel()
        answer(1, REFUSAL)
        // 1분마다 도는 접수가 다시 분류하기 전에 한 번 돌았다.
        startAssignedIssues.execute()
        val closed: OpenIssue = checkNotNull(issueTracker.open.remove(1))
        repeat(2) { pass() }
        assertEquals(TriageStatus.CLOSED, triageOf(1).status)
        issueTracker.add(closed)
        collectNewIssues.execute()
        assertEquals(TriageStatus.WAITING, triageOf(1).status)
        startAssignedIssues.execute()

        assertEquals(0, tasks(1), "다시 분류하기를 기다리지 않고 시작했다")
    }

    @Test
    @DisplayName("담당자가 답한 외부인의 이슈를 다시 분류하기 전에 닫았다가 다시 열어도, 답을 반영해 다시 분류한다")
    fun reclassifiesAnsweredAfterReopening() {
        asOutsider()
        issueTracker.add(outsideIssue(1))
        classifier.answer(NEEDS_INFO)
        pass()
        answer(1, "모바일은 뺍니다")
        // API key를 쓰는 에이전트면 앞의 분류에 쓴 금액이 적혀 있다.
        jdbcClient.sql("update issue_triage set charged_usd = 0.01").update()
        val closed: OpenIssue = checkNotNull(issueTracker.open.remove(1))
        classifier.reset()
        triageNextIssue.execute()
        assertEquals(TriageStatus.CLOSED, triageOf(1).status)
        issueTracker.add(closed)
        repeat(3) { pass() }

        assertTrue(comments.written.any { "답변을 반영해 이슈를 다시 분류합니다." in it })
        assertEquals(TriageStatus.DONE, triageOf(1).status, "답을 받고도 하루 동안 다시 분류하지 않고, 아무에게도 알리지 않는다")
    }

    @Test
    @DisplayName("외부인이 자기 이슈를 닫았다 여는 것으로, 하지 말라고 한 담당자의 답을 건너뛰어 작업을 시작하게 하지 못한다")
    fun outsiderCannotBypassRefusal() {
        asOutsider()
        askWithEarlyLabel(outsideIssue(1))
        answer(1, REFUSAL)
        jdbcClient.sql("update issue_triage set charged_usd = 0.01").update()
        val closed: OpenIssue = checkNotNull(issueTracker.open.remove(1))
        triageNextIssue.execute()
        issueTracker.add(closed)
        pass()
        pass()

        assertEquals(0, tasks(1), comments.written.last())
    }

    @Test
    @DisplayName("외부인은 자기 이슈를 닫았다 여는 것으로, 답을 받지 않은 질문을 건너뛰어 작업을 시작하게 하지 못한다")
    fun outsiderCannotBypassQuestion() {
        asOutsider()
        askWithEarlyLabel(outsideIssue(1))
        val closed: OpenIssue = checkNotNull(issueTracker.open.remove(1))
        pass()
        issueTracker.add(closed)
        pass()
        pass()

        assertEquals(0, tasks(1), "아무도 답하지 않았고 다시 분류하지도 않았다: ${triageOf(1).status}")
    }

    @Test
    @DisplayName("질문을 본 뒤 붙인 라벨로 작업을 이미 시작했으면, 뒤늦게 끝난 분류가 라벨을 새로 붙이라고 하지 않는다")
    fun commentFitsStartedWork() {
        open(1)
        classifier.answer(NEEDS_INFO)
        pass()
        answer(1, "문서만 고칩니다")
        issueTracker.label(1, IssueLabel.ADE, WRITER, Instant.now().plusSeconds(1))
        classifier.answer(OUT_OF_SCOPE)
        repeat(2) { pass() }

        assertEquals(1, tasks(1))
        val result: String = comments.written.single { TriageResult.REPORT_TITLE in it }
        assertFalse("`ade` 라벨을 새로 붙여 주세요" in result, result)
    }

    @Test
    @DisplayName("라벨을 새로 붙여야 시작한다고 알렸으면, 새로 붙이기 전에는 시작하지 않는다")
    fun commentFitsLaterStart() {
        open(2)
        issueTracker.label(2, IssueLabel.ADE, WRITER, Instant.now().minus(Duration.ofMinutes(5)))
        pass()
        repeat(2) { startAssignedIssues.execute() }
        assertEquals(1, tasks(2))
        open(1)
        classifier.answer(NEEDS_INFO)
        pass()
        // 앞의 작업이 자리를 기다리고 있어 라벨을 붙여도 바로 시작하지 않는다.
        jdbcClient.sql("update reply set sent_at = sent_at - interval 1 minute").update()
        issueTracker.label(1, IssueLabel.ADE, WRITER, Instant.now().minusSeconds(1))
        startAssignedIssues.execute()
        assertEquals(0, tasks(1))
        answer(1, REFUSAL)
        classifier.answer(OUT_OF_SCOPE)
        repeat(2) { pass() }
        assertTrue(comments.written.any { TriageResult.REPORT_TITLE in it && "`ade` 라벨을 새로 붙여 주세요" in it })
        jdbcClient.sql("update task set status = 'FAILED'").update()
        pass()

        assertEquals(0, tasks(1), comments.written.last())
    }

    @Test
    @DisplayName("외부인의 이슈에 번호로 답하고 needs-human을 뗀 뒤 바로 `ade`를 붙여도 답을 잃지 않는다")
    fun keepsAnswerWhenHandedOver() {
        asOutsider()
        issueTracker.add(outsideIssue(1))
        classifier.answer(NEEDS_INFO)
        pass()
        assertTrue("needs-human" in labelsOf(1))
        say(1, "2")
        issueTracker.unlabel(1, IssueLabel.NEEDS_HUMAN, WRITER, at = Instant.now().plusSeconds(1))
        issueTracker.label(1, IssueLabel.ADE, WRITER, Instant.now().plusSeconds(2))
        classifier.reset()
        startAssignedIssues.execute()
        assertEquals(0, tasks(1))
        repeat(3) { pass() }

        assertEquals(1, tasks(1))
        // 승인한 글로 하는 작업에는 질문의 댓글을 넣지 않는다(HttpIssueReader). 남는 것은 "2"뿐이다.
        assertTrue(comments.written.filter { "답변이 필요합니다" in it }.all { TriageResult.isReportedIn(it) })
        val question: Inquiry = questionsOf(1).single()
        assertEquals("모든 화면을 고칩니다.", question.answer?.text, "질문은 ${question.status}이고 답은 저장하지 않았다")
    }

    @Test
    @DisplayName("댓글 없이 needs-human을 떼어 추천을 고른 뒤 `ade`를 붙여도, 고른 것을 잃지 않는다")
    fun keepsRecommendationWhenHandedOver() {
        open(1)
        // 작은 수정(T1)으로 분류한 이슈만 라벨만 떼어도 추천대로 진행한다.
        classifier.answer(NEEDS_INFO.replace("\"T2\"", "\"T1\""))
        pass()
        issueTracker.unlabel(1, IssueLabel.NEEDS_HUMAN, WRITER, at = Instant.now().plusSeconds(1))
        // 댓글을 쓰고 있을 수 있어 2분을 기다린다.
        keepNeedsHumanLabels.execute()
        issueTracker.label(1, IssueLabel.ADE, WRITER, Instant.now().plusSeconds(2))
        classifier.reset()
        repeat(2) { pass() }
        assertEquals(0, tasks(1))
        issueTracker.changes[1 to IssueLabel.NEEDS_HUMAN] = with(issueTracker.changes.getValue(1 to IssueLabel.NEEDS_HUMAN)) { LabelChange(isAttached, login, userId, isServer, isBot, Instant.now().minusSeconds(150)) }
        jdbcClient.sql("update reply set sent_at = sent_at - interval 10 minute").update()
        repeat(3) { pass() }

        assertEquals(1, tasks(1))
        val question: Inquiry = questionsOf(1).single()
        assertEquals(1, question.answer?.option, "질문은 ${question.status}이고, 추천을 골랐다는 것은 어디에도 남지 않았다")
    }

    @Test
    @DisplayName("작업이 필요 없다는 결과면 한 번만 거절하고, 라벨을 새로 붙이면 시작한다")
    fun refusesOnceThenStarts() {
        askWithEarlyLabel()
        answer(1, REFUSAL)
        classifier.answer(OUT_OF_SCOPE)
        repeat(5) { pass() }
        assertEquals(0, tasks(1))
        assertEquals(1, comments.written.count { "작업을 시작하지 않았습니다" in it })
        issueTracker.unlabel(1, IssueLabel.ADE, WRITER)
        issueTracker.label(1, IssueLabel.ADE, WRITER, Instant.now().plusSeconds(1))
        repeat(2) { pass() }
        assertEquals(1, tasks(1))
    }

    @Test
    @DisplayName("세 번째 분류도 서버가 멈춰 끝났을 때, 작업을 접수하는 것과 겹쳐도 질문하지 않는다")
    fun givingUpSeesConcurrentTask() {
        open(1)
        collectNewIssues.execute()
        jdbcClient.sql("update issue_triage set status = 'RUNNING', attempts = 3, started_at = utc_timestamp(6)").update()
        val submitting = thread { transactionTemplate.executeWithoutResult { startTask(1).also { Thread.sleep(1500) } } }
        Thread.sleep(700)
        triageNextIssue.execute()
        submitting.join()

        assertEquals(1, tasks(1))
        assertEquals(TriageStatus.FAILED, triageOf(1).status)
        assertEquals(0, openQuestions(1), "진행 중인 작업이 있는데 질문이 열려 있다")
    }

    @Test
    @DisplayName("답한 이슈의 재분류가 사용 한도로 하루 넘게 미뤄져도, 외부인의 하루 상한 때문에 더 밀리지 않는다")
    fun answeredSurvivesLongPostponement() {
        asOutsider()
        issueTracker.add(outsideIssue(1))
        classifier.answer(NEEDS_INFO)
        pass()
        answer(1, "모바일은 뺍니다")
        classifier.behavior = { AgentResult(AgentOutcome.LIMIT_EXCEEDED) }
        pass()
        assertEquals(TriageStatus.WAITING, triageOf(1).status)
        // 주간 한도가 풀릴 때까지 이틀이 지났다.
        jdbcClient.sql("update issue_triage set started_at = started_at - interval 2 day, next_attempt_at = null").update()
        jdbcClient.sql("update resource set triage_limit_until = triage_limit_until - interval 2 day where triage_limit_until is not null").update()
        jdbcClient.sql("update inquiry set asked_at = asked_at - interval 2 day, closed_at = closed_at - interval 2 day").update()
        fillOutsideQuota()
        classifier.reset()
        repeat(2) { pass() }

        assertEquals(TriageStatus.DONE, triageOf(1).status)
    }

    @Test
    @DisplayName("보관했다가 되살린 프로젝트에서, 답을 받지 않은 이슈의 작업을 먼저 붙인 `ade` 라벨로 시작하지 않는다")
    fun doesNotStartUnansweredAfterRestoring() {
        askWithEarlyLabel()
        archiveProject.execute(viewer, project.id, get(project).version)
        restoreProject.execute(viewer, project.id)
        // 다시 확인하고 활성화했다.
        jdbcClient.sql("update project set state = 'READY', active_revision_id = (select r.id from project_revision r where r.project_id = project.id order by r.revision desc limit 1) where id = ?").param(project.id.value).update()
        repeat(2) { pass() }

        assertEquals(0, tasks(1), comments.written.joinToString("\n---\n"))
    }

    @Test
    @DisplayName("분류를 저장하는 것과 작업 접수가 겹쳐도, 진행 중인 작업이 있는 이슈에 열린 질문이 남지 않는다")
    fun survivesFinishAndSubmit() {
        val failures: MutableList<String> = CopyOnWriteArrayList()
        (1..30).forEach { number ->
            open(number)
            classifier.answer(NEEDS_INFO)
            collectNewIssues.execute()
            jdbcClient.sql("update issue_triage set started_at = started_at - interval 2 day where status = 'DONE'").update()
            race(failures, "분류 #$number" to { Thread.sleep((number % 6) * 3L).also { triageNextIssue.execute() } }, "작업 #$number" to { Thread.sleep((number % 5) * 4L).also { startTask(number) } })
            assertEquals(1, tasks(number))
            assertEquals(TriageStatus.DONE, triageOf(number).status)
            assertEquals(0, openQuestions(number), "이슈 $number")
        }
        assertEquals(emptyList<String>(), failures.toList())
    }

    @Test
    @DisplayName("두 번 물어도 답을 모두 프롬프트에 넣고, 자동 모드에서 마지막 결과로 라벨을 한 번만 붙이고 시작한다")
    fun twoRoundsInAutoMode() {
        chooseIssueFlow.execute(viewer, project.id, IssueFlowMode.AUTO)
        issueTracker.writers += "octo"
        open(1)
        classifier.answer(NEEDS_INFO)
        pass()
        answer(1, "첫째 답")
        pass()
        assertEquals(setOf("needs-human"), labelsOf(1))
        answer(1, "둘째 답")
        classifier.reset()
        repeat(6) { pass() }

        val prompt: String = classifier.jobs.single().prompt
        assertTrue("답: 첫째 답" in prompt && "답: 둘째 답" in prompt)
        assertEquals(setOf("bug", "tier:T1", "ade"), labelsOf(1))
        assertEquals(1, tasks(1))
        assertEquals(1, issueTracker.calls.count { it.startsWith("addLabels") && "bug" in it })
        assertEquals(1, comments.written.count { TriageResult.REPORT_TITLE in it })
    }

    @Test
    @DisplayName("담당자가 한 번 답한 뒤 외부인이 닫았다 여는 것을 되풀이해도 모델 호출과 멘션이 늘지 않는다")
    fun limitsReopeningAfterAnswer() {
        asOutsider()
        classifier.answer(NEEDS_INFO)
        issueTracker.add(outsideIssue(1))
        pass()
        answer(1, "모바일은 뺍니다")
        repeat(15) {
            issueTracker.open.remove(1)
            triageNextIssue.execute()
            pass()
            issueTracker.add(outsideIssue(1))
            pass()
        }
        assertTrue(classifier.jobs.size <= 3, "모델 호출 ${classifier.jobs.size}번")
        assertTrue(comments.written.count { "답변이 필요합니다." in it } <= 3)
    }

    // `ade` 라벨을 먼저 붙인 이슈에 질문이 달렸다.
    private fun askWithEarlyLabel(issue: OpenIssue? = null) {
        if (issue == null) open(1) else issueTracker.add(issue)
        issueTracker.label(1, IssueLabel.ADE, WRITER, Instant.now().minus(Duration.ofMinutes(5)))
        // 분류가 먼저 끝났다고 보게 한다.
        collectNewIssues.execute()
        classifier.answer(NEEDS_INFO)
        triageNextIssue.execute()
        pass()
        assertEquals(0, tasks(1))
        assertEquals(1, openQuestions(1))
    }

    private fun answer(number: Int, text: String) {
        answerInquiry.execute(questionsOf(number).single { it.isOpen }.id, InquiryChoice.Text(text), viewer)
    }

    private fun fillOutsideQuota() = repeat(limits.outsidePerDay) { index ->
        jdbcClient.sql("insert into issue_triage (id, project_id, repo, issue_number, author, trusted, status, attempts, created_at, started_at, labeled_at, kind, grade, decision, reason, finished_at) values (?, ?, 'octo/x', ?, 'spammer', false, 'DONE', 1, utc_timestamp(6), utc_timestamp(6), utc_timestamp(6), 'BUG', 'T1', 'OUT_OF_SCOPE', '광고', utc_timestamp(6))")
            .params(TriageId.next().value, project.id.value, 100 + index).update()
    }

    private fun asOutsider() {
        issueReader.issue = { Issue(it, "제목", "본문", OUTSIDER, comments = emptyList()) }
    }

    private fun outsideIssue(number: Int) = OpenIssue(number, "이슈", OUTSIDER, emptySet(), assignees = emptyList(), Instant.now().minus(Duration.ofMinutes(20)))

    private fun race(failures: MutableList<String>, vararg works: Pair<String, () -> Unit>) {
        val barrier = CyclicBarrier(works.size)
        works.map { (name, work) ->
            thread {
                barrier.await()
                try {
                    work()
                } catch (e: Exception) {
                    failures += "$name: ${generateSequence<Throwable>(e) { it.cause }.last()}"
                }
            }
        }.forEach { it.join() }
    }

    private fun startTask(number: Int) =
        submitProjectTask.execute(viewer, project.id, SubmissionKey(UUID.randomUUID().toString()), ProjectTaskRequest(number, scope = null, instruction = null, agent = null, after = emptyList()))

    // 등록한 지 20분이 지나 분류를 기다리지 않는다.
    private fun open(number: Int) =
        issueTracker.add(OpenIssue(number, "이슈 $number", IssueAuthor("octo", "OWNER"), emptySet(), assignees = emptyList(), Instant.now().minus(Duration.ofMinutes(20))))

    private fun turnOnAt(since: Instant) {
        jdbcClient.sql("update project_issue_flow set since = ?").param(java.sql.Timestamp.valueOf(java.time.LocalDateTime.ofInstant(since, java.time.ZoneOffset.UTC))).update()
    }

    private fun say(number: Int, text: String) {
        written++
        comments.posted += PostedComment(number, isPullRequest = false, Remark("https://github.test/issues/$number#issuecomment-$written", IssueAuthor(WRITER, "COLLABORATOR"), text, Instant.now()), Instant.now())
    }

    private fun pass() {
        collectNewIssues.execute()
        startAssignedIssues.execute()
        triageNextIssue.execute()
        sendReplies.execute()
        keepNeedsHumanLabels.execute()
        sendReplies.execute()
    }

    private fun tasks(number: Int): Int = taskRepository.findAll(project.ref, number).size

    private fun openQuestions(number: Int): Int = questionsOf(number).count { it.isOpen }

    private fun labelsOf(number: Int): Set<String> = issueTracker.open.getValue(number).labels

    private fun triageOf(number: Int): IssueTriage = checkNotNull(issueTriageRepository.findByIssue(project.id, number))

    private fun questionsOf(number: Int): List<Inquiry> = inquiryRepository.findAll(project.ref, number)

    companion object {
        private const val WRITER = "octocat"
        private const val REFUSAL = "이 이슈는 진행하지 않습니다. 작업하지 마세요."
        private val OUTSIDER = IssueAuthor("stranger", "NONE")
        private const val NEEDS_INFO = """{"kind": "BUG", "grade": "T2", "decision": "NEEDS_INFO", "options": ["로그인 화면으로 보고 진행합니다.", "모든 화면을 고칩니다."], "reason": "어느 화면인지 알 수 없습니다."}"""
        private const val OUT_OF_SCOPE = """{"kind": "BUG", "grade": "T1", "decision": "OUT_OF_SCOPE", "reason": "담당자가 진행하지 않기로 했습니다."}"""
    }
}
