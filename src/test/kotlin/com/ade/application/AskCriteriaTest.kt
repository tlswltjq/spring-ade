package com.ade.application

import com.ade.FakeIssueClassifier
import com.ade.FakeIssueReader
import com.ade.ProjectAppTest
import com.ade.domain.AttemptId
import com.ade.domain.FiledIssue
import com.ade.domain.Inquiry
import com.ade.domain.InquiryChoice
import com.ade.domain.InquiryStatus
import com.ade.domain.IssueAuthor
import com.ade.domain.IssueDraft
import com.ade.domain.IssueFlowMode
import com.ade.domain.IssueLabel
import com.ade.domain.IssueSource
import com.ade.domain.IssueTriage
import com.ade.domain.IssueTriager
import com.ade.domain.OpenIssue
import com.ade.domain.PostedComment
import com.ade.domain.Project
import com.ade.domain.ProjectState
import com.ade.domain.Remark
import com.ade.domain.TaskId
import com.ade.domain.TriageDecision
import com.ade.domain.TriageStatus
import com.ade.storage.FiledIssueRepository
import com.ade.storage.InquiryRepository
import com.ade.storage.IssueTriageRepository
import com.ade.storage.TaskRepository
import com.ade.testAgent
import java.time.Duration
import java.time.Instant
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired

// INTENT.md가 있는 저장소에서, 완료 조건이 없는 T2 이슈를 스스로 시작하지 않고 묻는다.
class AskCriteriaTest(
    @param:Autowired private val keepNeedsHumanLabels: KeepNeedsHumanLabels,
    @param:Autowired private val collectNewIssues: CollectNewIssues,
    @param:Autowired private val triageNextIssue: TriageNextIssue,
    @param:Autowired private val startAssignedIssues: StartAssignedIssues,
    @param:Autowired private val sendReplies: SendReplies,
    @param:Autowired private val answerInquiry: AnswerInquiry,
    @param:Autowired private val chooseIssueFlow: ChooseIssueFlow,
    @param:Autowired private val registerAgent: RegisterAgent,
    @param:Autowired private val classifier: FakeIssueClassifier,
    @param:Autowired private val issueReader: FakeIssueReader,
    @param:Autowired private val inquiryRepository: InquiryRepository,
    @param:Autowired private val issueTriageRepository: IssueTriageRepository,
    @param:Autowired private val filedIssueRepository: FiledIssueRepository,
    @param:Autowired private val taskRepository: TaskRepository,
) : ProjectAppTest() {
    private lateinit var project: Project

    @BeforeEach
    fun turnOn() {
        clean()
        registerAgent.execute(testAgent())
        project = createProject(ProjectState.READY)
        chooseIssueFlow.execute(viewer, project.id, IssueFlowMode.AUTO)
        issueTracker.writers += WRITER
        issueTracker.intent = "# 의도\n\n완료 조건은 사람이 쓰거나 승인합니다."
    }

    @AfterEach
    fun clean() {
        listOf("needs_human_label", "issue_assignment", "issue_triage", "project_issue_flow", "issue_title", "filed_issue", "submission_key", "reply", "restored_task", "restoration", "auto_merge", "project_auto_merge", "pull_request", "task_prior", "task", "agent_version", "agent")
            .forEach { jdbcClient.sql("delete from $it").update() }
        classifier.reset()
        issueReader.issue = null
    }

    @Test
    @DisplayName("완료 조건이 없는 T2는 초안을 보여 주고 묻는다. 라벨을 떼어 승인하면 모델이 다시 없다고 해도 시작하고, 승인한 조건을 이슈에 남긴다")
    fun startsAfterApproval() {
        open(1)
        classifier.answer(LACKING)
        repeat(3) { pass() }

        assertEquals(setOf("needs-human"), labelsOf(1))
        assertEquals(0, tasksOf(1))
        assertEquals(TriageDecision.NEEDS_CRITERIA, triageOf(1).result?.decision)
        val asked: String = comments.written.single()
        assertTrue(listOf("완료 조건 초안:", "- 검색어를 지우는 버튼이 있다.", "- 버튼을 누르면 목록이 처음으로 돌아온다.", "추천한 1번으로 진행합니다", "완료 조건 확인 필요").all { it in asked }, asked)

        // 라벨만 떼면 댓글을 쓰는 중일 수 있어 2분을 기다린다.
        jdbcClient.sql("update reply set sent_at = sent_at - interval 10 minute").update()
        issueTracker.unlabel(1, IssueLabel.NEEDS_HUMAN, WRITER, at = Instant.now().minusSeconds(150))
        repeat(4) { pass() }

        assertEquals(setOf("enhancement", "tier:T2", "ade"), labelsOf(1), comments.written.joinToString("\n---\n"))
        assertEquals(1, tasksOf(1))
        assertEquals(listOf(InquiryStatus.ANSWERED), questionsOf(1).map { it.status })
        val report: String = comments.written.single { "### 분류 결과: 작업 필요" in it }
        assertTrue("완료 조건(${questionsOf(1).single().id.label}에서 승인):\n\n- 검색어를 지우는 버튼이 있다.\n- 버튼을 누르면 목록이 처음으로 돌아온다.\n\n답변에 덧붙인 말" in report, report)
        assertFalse(triageOf(1).result!!.lacksCriteria)
    }

    @Test
    @DisplayName("고칠 말을 덧붙여 승인해도 시작한다. 질문의 댓글을 달기 전에 화면에서 답해도 승인한 조건이 이슈에 남는다")
    fun startsAfterApprovalWithAddition() {
        open(1)
        classifier.answer(LACKING)
        collectNewIssues.execute()
        triageNextIssue.execute()
        answerInquiry.execute(questionsOf(1).single().id, InquiryChoice.Option(1, "버튼은 오른쪽에 둡니다."), viewer)
        repeat(4) { pass() }

        assertEquals(1, tasksOf(1))
        assertTrue(comments.written.any { "### 분류 결과: 작업 필요" in it && "- 검색어를 지우는 버튼이 있다." in it })
        assertTrue(comments.written.any { "버튼은 오른쪽에 둡니다." in it })
    }

    @Test
    @DisplayName("글로 답하면 답에 완료 조건이 있는지 모델이 다시 보고, 여전히 없으면 다시 묻는다")
    fun asksAgain() {
        open(1)
        classifier.answer(LACKING)
        repeat(2) { pass() }
        reply(1, "아직 생각해 보지 않았습니다.", minutes = 8)
        repeat(3) { pass() }
        assertEquals(listOf(InquiryStatus.ANSWERED, InquiryStatus.OPEN), questionsOf(1).map { it.status })
        assertEquals(0, tasksOf(1))

        classifier.answer(HAVING)
        reply(1, "버튼을 누르면 검색어가 지워지면 됩니다.", minutes = 2)
        repeat(4) { pass() }
        assertEquals(1, tasksOf(1), comments.written.joinToString("\n---\n"))
        assertTrue("버튼을 누르면 검색어가 지워지면 됩니다." in classifier.jobs.last().prompt)
    }

    @Test
    @DisplayName("완료 조건이 있는 T2와, 완료 조건이 없는 T1은 묻지 않고 시작한다")
    fun startsAtOnce() {
        open(1)
        classifier.answer(HAVING)
        repeat(3) { pass() }
        assertEquals(1, tasksOf(1))

        jdbcClient.sql("update task set status = 'NO_CHANGES'").update()
        open(2)
        classifier.answer(LACKING.replace("T2", "T1"))
        repeat(3) { pass() }
        assertEquals(1, tasksOf(2))
        assertEquals(emptyList<Inquiry>(), questionsOf(1) + questionsOf(2))
        assertFalse(comments.written.any { "완료 조건" in it }, comments.written.joinToString("\n---\n"))
    }

    @Test
    @DisplayName("INTENT.md가 없는 저장소에서는 완료 조건을 묻지 않고 시작한다")
    fun ignoresWithoutIntent() {
        issueTracker.intent = null
        open(1)
        classifier.answer(LACKING)
        repeat(3) { pass() }

        assertEquals(1, tasksOf(1))
        assertFalse(classifier.jobs.any { "INTENT.md" in it.prompt || "hasCriteria" in it.prompt })
        assertFalse(comments.written.any { "완료 조건" in it })
    }

    @Test
    @DisplayName("사람이 라벨을 붙여야 시작하는 이슈에는 묻지 않고 초안만 보여 준다")
    fun showsDraft() {
        chooseIssueFlow.execute(viewer, project.id, IssueFlowMode.TRIAGE)
        open(1)
        open(2, assignees = listOf(WRITER))
        classifier.answer(LACKING)
        repeat(4) { pass() }
        chooseIssueFlow.execute(viewer, project.id, IssueFlowMode.AUTO)
        open(3, assignees = listOf(WRITER))
        repeat(3) { pass() }

        assertEquals(listOf(setOf("enhancement", "tier:T2")), (1..3).map { labelsOf(it) }.distinct())
        assertEquals(emptyList<Inquiry>(), (1..3).flatMap { questionsOf(it) })
        assertEquals(3, comments.written.count { "아직 승인받지 않은 내용입니다" in it && "- 검색어를 지우는 버튼이 있다." in it }, comments.written.joinToString("\n---\n"))
        assertTrue(triageOf(1).result!!.lacksCriteria)
    }

    @Test
    @DisplayName("사람이 `ade` 라벨을 붙인 이슈는 막지 않는다. 분류하기 전, 질문하기 직전, 질문을 본 뒤에 붙여도 같다")
    fun startsLabeledByPerson() {
        classifier.answer(LACKING)
        open(1)
        issueTracker.label(1, IssueLabel.ADE, WRITER, Instant.now())
        repeat(3) { pass() }
        assertEquals(1, tasksOf(1), comments.written.joinToString("\n---\n"))
        assertEquals(emptyList<Inquiry>(), questionsOf(1))

        jdbcClient.sql("update task set status = 'NO_CHANGES'").update()
        open(2)
        collectNewIssues.execute()
        triageNextIssue.execute()
        // 질문을 저장했지만 아직 이슈에 달지 않았다.
        issueTracker.label(2, IssueLabel.ADE, WRITER, Instant.now().minusSeconds(5))
        repeat(2) { pass() }
        assertEquals(1, tasksOf(2), comments.written.joinToString("\n---\n"))
        assertEquals(listOf(InquiryStatus.WITHDRAWN), questionsOf(2).map { it.status })

        jdbcClient.sql("update task set status = 'NO_CHANGES'").update()
        open(3)
        repeat(2) { pass() }
        assertTrue("needs-human" in labelsOf(3))
        issueTracker.label(3, IssueLabel.ADE, WRITER, Instant.now().plusSeconds(1))
        repeat(2) { pass() }
        assertEquals(1, tasksOf(3))
        assertEquals(listOf(InquiryStatus.WITHDRAWN), questionsOf(3).map { it.status })
    }

    @Test
    @DisplayName("사람이 붙인 등급을 따른다. 모델이 초안을 쓰지 않았으면 라벨만 떼어 승인할 수 없다")
    fun followsGradeByPerson() {
        open(1, labels = setOf("tier:T2"))
        open(2, labels = setOf("tier:T1"))
        classifier.behavior = { job -> FakeIssueClassifier().apply { answer(if ("분류할 이슈 #1" in job.prompt) """{"kind": "BUG", "grade": "T1", "decision": "WORK", "hasCriteria": false, "reason": "이유"}""" else LACKING) }.behavior(job) }
        repeat(4) { pass() }

        assertEquals(TriageDecision.NEEDS_CRITERIA, triageOf(1).result?.decision)
        assertEquals(1, tasksOf(2))
        assertTrue(comments.written.any { "이슈의 완료 조건을 알려 주세요." in it && "추천 선택지가 없는 질문" in it }, comments.written.joinToString("\n---\n"))
    }

    @Test
    @DisplayName("분류한 뒤에 사람이 등급을 T2로 바꿨는데 완료 조건이 없으면 스스로 시작하지 않는다. 라벨을 붙이기 전이든 뒤든 같다")
    fun checksChangedGrade() {
        classifier.answer(LACKING.replace("T2", "T1"))
        open(1)
        collectNewIssues.execute()
        triageNextIssue.execute()
        assertEquals(setOf("enhancement", "tier:T1", "ade"), labelsOf(1))
        issueTracker.open[1] = issueTracker.open.getValue(1).let { OpenIssue(1, it.title, it.author, setOf("enhancement", "tier:T2", "ade"), emptyList(), it.createdAt) }
        startAssignedIssues.execute()
        sendReplies.execute()
        assertEquals(0, tasksOf(1))
        assertTrue(comments.written.any { "등급이 T2로 바뀌었지만 완료 조건이 없어" in it }, comments.written.joinToString("\n---\n"))

        // 분류는 저장했지만 GitHub에 연결하지 못해 라벨을 붙이지 못한 사이에 바꿨다.
        open(2)
        collectNewIssues.execute()
        triageNextIssue.execute()
        jdbcClient.sql("update issue_triage set labeled_at = null where issue_number = 2").update()
        open(2, labels = setOf("tier:T2"))
        collectNewIssues.execute()
        repeat(2) { pass() }
        assertFalse("ade" in labelsOf(2))
    }

    @Test
    @DisplayName("작업 중에 ADE가 등록한 이슈는 완료 조건이 적혀 있어도 사람이 승인해야 시작한다. 화면에서 사람이 등록한 이슈는 묻지 않는다")
    fun asksForFindings() {
        issueTracker.closedAuthors += 21 to IssueAuthor(WRITER, "OWNER")
        classifier.answer(HAVING.replace("[]", """["저장하면 알림이 한 번만 나온다."]"""))
        file(1, IssueSource.Work(TaskId.next(), AttemptId("att_21"), number = 21), depth = 1)
        file(2, IssueSource.Screen(viewer.userId, viewer.login), depth = 0)
        repeat(4) { pass() }

        assertEquals(TriageDecision.NEEDS_CRITERIA, triageOf(1).result?.decision)
        assertEquals(listOf(0, 1), listOf(tasksOf(1), tasksOf(2)))
        assertTrue(comments.written.any { "- 저장하면 알림이 한 번만 나온다." in it })
        assertEquals(listOf(true, false), classifier.jobs.map { "ADE가 작업하다가 등록했습니다" in it.prompt })
    }

    @Test
    @DisplayName("스스로 시작할 이슈인지 확인하지 못하면 시작하지 않고 묻는다. INTENT.md를 읽지 못하면 분류를 미룬다")
    fun asksOnOutage() {
        open(1)
        classifier.behavior = { job -> FakeIssueClassifier().apply { answer(LACKING) }.behavior(job).also { issueTracker.brokenIssues += 1 } }
        collectNewIssues.execute()
        triageNextIssue.execute()
        issueTracker.brokenIssues.clear()
        repeat(2) { pass() }
        assertEquals(TriageDecision.NEEDS_CRITERIA, triageOf(1).result?.decision)
        assertEquals(0, tasksOf(1))
    }

    @Test
    @DisplayName("T2인데 완료 조건이 있는지 답하지 않거나, 없다면서 초안이 없으면 다시 묻고 세 번까지만 한다")
    fun rejectsMissingAnswer() {
        open(1)
        classifier.answer("""{"kind": "BUG", "grade": "T2", "decision": "WORK", "reason": "이유"}""")
        repeat(IssueTriager.MAX_ATTEMPTS) {
            pass()
            jdbcClient.sql("update issue_triage set next_attempt_at = null where status = 'WAITING'").update()
        }
        repeat(2) { pass() }
        assertEquals(TriageStatus.FAILED, triageOf(1).status)
        assertEquals(0, tasksOf(1))
    }

    private fun open(number: Int, labels: Set<String> = emptySet(), assignees: List<String> = emptyList(), author: IssueAuthor = IssueAuthor(WRITER, "OWNER")) =
        issueTracker.add(OpenIssue(number, "이슈 $number", author, labels, assignees, Instant.now()))

    private fun file(number: Int, source: IssueSource, depth: Int) {
        val issue: FiledIssue = FiledIssue.of(project.id, IssueDraft("등록한 이슈 $number", "본문"), source, depth, Instant.now())
        filedIssueRepository.append(issue)
        filedIssueRepository.update(issue.filedAs(number, Instant.now()))
        open(number, author = IssueAuthor("ade[bot]", "NONE", isServer = true))
    }

    // 그만큼 앞에서 댓글로 답하고 라벨을 뗐다. 그때까지 단 질문은 그보다 앞에 단 것으로 만든다.
    private fun reply(number: Int, text: String, minutes: Long) {
        val at: Instant = Instant.now().minus(Duration.ofMinutes(minutes))
        jdbcClient.sql("update reply set sent_at = sent_at - interval ? minute where sent_at > now(6) - interval 1 minute").param(minutes + 1).update()
        comments.posted += PostedComment(number, isPullRequest = false, Remark("https://github.test/issues/$number#issuecomment-$minutes", IssueAuthor(WRITER, "COLLABORATOR"), text, at), at)
        issueTracker.unlabel(number, IssueLabel.NEEDS_HUMAN, WRITER, at = at)
    }

    private fun pass() {
        collectNewIssues.execute()
        startAssignedIssues.execute()
        triageNextIssue.execute()
        sendReplies.execute()
        keepNeedsHumanLabels.execute()
        sendReplies.execute()
    }

    private fun tasksOf(number: Int): Int = taskRepository.findAll(project.ref, number).size

    private fun labelsOf(number: Int): Set<String> = issueTracker.open.getValue(number).labels

    private fun triageOf(number: Int): IssueTriage = checkNotNull(issueTriageRepository.findByIssue(project.id, number))

    private fun questionsOf(number: Int): List<Inquiry> = inquiryRepository.findAll(project.ref, number)

    companion object {
        private const val WRITER = "octocat"
        private const val LACKING =
            """{"kind": "ENHANCEMENT", "grade": "T2", "decision": "WORK", "hasCriteria": false, "criteria": ["검색어를 지우는 버튼이 있다.", "버튼을 누르면 목록이 처음으로 돌아온다."], "reason": "검색어를 지우는 버튼을 추가하는 일입니다."}"""
        private const val HAVING = """{"kind": "ENHANCEMENT", "grade": "T2", "decision": "WORK", "hasCriteria": true, "criteria": [], "reason": "검색어를 지우는 버튼을 추가하는 일입니다."}"""
    }
}
