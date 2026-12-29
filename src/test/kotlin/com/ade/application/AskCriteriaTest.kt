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
    @DisplayName("완료 조건이 없는 T2는 초안을 보여 주고 묻는다. 1번으로 답해 승인하면 모델이 다시 없다고 해도 시작하고, 승인한 조건을 이슈에 남긴다")
    fun startsAfterApproval() {
        open(1)
        classifier.answer(LACKING)
        repeat(3) { pass() }

        assertEquals(setOf("needs-human"), labelsOf(1))
        assertEquals(0, tasksOf(1))
        assertEquals(TriageDecision.NEEDS_CRITERIA, triageOf(1).result?.decision)
        val asked: String = comments.written.single()
        assertTrue(listOf("완료 조건 초안:", "- 검색어를 지우는 버튼이 있다.", "- 버튼을 누르면 목록이 처음으로 돌아온다.", "댓글 없이 라벨만 떼면 라벨을 뗀 분을 담당자로 지정하고", "완료 조건 확인 필요").all { it in asked }, asked)
        assertFalse("추천한 1번으로 진행합니다" in asked, asked)

        reply(1, "1", minutes = 5)
        repeat(4) { pass() }

        assertEquals(setOf("enhancement", "tier:T2", "ade"), labelsOf(1), comments.written.joinToString("\n---\n"))
        assertEquals(1, tasksOf(1))
        assertEquals(listOf(InquiryStatus.ANSWERED), questionsOf(1).map { it.status })
        val report: String = comments.written.single { "### 분류 결과: 작업 필요" in it }
        assertTrue("완료 조건(${questionsOf(1).single().id.label}에서 승인):\n\n- 검색어를 지우는 버튼이 있다.\n- 버튼을 누르면 목록이 처음으로 돌아온다.\n\n답변에 덧붙인 말" in report, report)
        assertFalse(triageOf(1).result!!.lacksCriteria)
    }

    @Test
    @DisplayName("댓글 없이 needs-human 라벨만 떼면 초안을 승인한 것이 아니다. 라벨을 뗀 사람을 담당자로 지정하고 시작하지 않는다. 모델이 T1이라고 했어도 사람이 T2로 붙인 이슈면 같다")
    fun handsOverWhenOnlyLabelIsRemoved() {
        open(1)
        open(2, labels = setOf("tier:T2"))
        classifier.behavior = { job -> FakeIssueClassifier().apply { answer(if ("분류할 이슈 #2" in job.prompt) LACKING.replace("\"T2\"", "\"T1\"") else LACKING) }.behavior(job) }
        repeat(4) { pass() }
        assertEquals(listOf(TriageDecision.NEEDS_CRITERIA, TriageDecision.NEEDS_CRITERIA), listOf(1, 2).map { triageOf(it).result?.decision }, dump(1) + dump(2))
        assertTrue(comments.written.filter { "완료 조건 초안:" in it }.let { asked -> asked.size == 2 && asked.all { "라벨을 뗀 분을 담당자로 지정하고" in it && "등급 T2" in it && "추천한 1번으로 진행합니다" !in it } }, comments.written.joinToString("\n---\n"))

        // 라벨만 떼면 댓글을 쓰는 중일 수 있어 2분을 기다린다.
        jdbcClient.sql("update reply set sent_at = sent_at - interval 10 minute").update()
        listOf(1, 2).forEach { issueTracker.unlabel(it, IssueLabel.NEEDS_HUMAN, WRITER, at = Instant.now().minusSeconds(150)) }
        repeat(4) { pass() }

        listOf(1, 2).forEach { number ->
            assertEquals(0, tasksOf(number), dump(number))
            assertEquals(listOf(WRITER), issueTracker.open.getValue(number).assignees, dump(number))
            assertEquals(listOf(InquiryStatus.WITHDRAWN), questionsOf(number).map { it.status }, dump(number))
            assertFalse("ade" in labelsOf(number) || "needs-human" in labelsOf(number), dump(number))
        }
        assertEquals(2, comments.written.count { "님을 담당자로 지정했습니다" in it }, comments.written.joinToString("\n---\n"))
        assertTrue(comments.written.none { "에서 승인)" in it }, comments.written.joinToString("\n---\n"))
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
        assertEquals(3, comments.written.count { "아직 승인받지 않은 내용이므로" in it && "- 검색어를 지우는 버튼이 있다." in it }, comments.written.joinToString("\n---\n"))
        assertTrue(triageOf(1).result!!.lacksCriteria)
    }

    @Test
    @DisplayName("초안을 본 뒤 `ade` 라벨을 붙이고 댓글 없이 needs-human 라벨도 뗐으면, 담당자로 지정하지 않고 질문을 취소한 뒤 시작한다")
    fun startsWhenLabeledThenOnlyLabelIsRemoved() {
        classifier.answer(LACKING)
        open(1)
        repeat(2) { pass() }
        assertTrue("needs-human" in labelsOf(1), dump(1))

        // 라벨만 떼면 2분을 기다린다. 이슈 자동 처리를 켜기 전에 붙인 `ade` 라벨은 보지 않으므로 그 시각은 옮기지 않는다.
        jdbcClient.sql("update reply set sent_at = sent_at - interval 10 minute").update()
        issueTracker.label(1, IssueLabel.ADE, WRITER, Instant.now())
        issueTracker.unlabel(1, IssueLabel.NEEDS_HUMAN, WRITER, at = Instant.now().minusSeconds(150))
        repeat(4) { pass() }

        assertEquals(1, tasksOf(1), dump(1))
        assertEquals(emptyList<String>(), issueTracker.open.getValue(1).assignees, dump(1))
        assertEquals(listOf(InquiryStatus.WITHDRAWN), questionsOf(1).map { it.status }, dump(1))
        assertFalse("needs-human" in labelsOf(1), dump(1))
        assertEquals(1, comments.written.count { "`ade` 라벨이 있어 담당자로 지정하지 않았습니다" in it }, comments.written.joinToString("\n---\n"))
        assertTrue(comments.written.none { "님을 담당자로 지정했습니다" in it || "에서 승인)" in it }, comments.written.joinToString("\n---\n"))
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
    @DisplayName("사람이 붙인 등급을 따른다. 모델이 초안을 쓰지 않았으면 완료 조건을 적어 달라고 묻고, 사람이 붙인 등급을 질문에 적는다")
    fun followsGradeByPerson() {
        open(1, labels = setOf("tier:T2"))
        open(2, labels = setOf("tier:T1"))
        classifier.behavior = { job -> FakeIssueClassifier().apply { answer(if ("분류할 이슈 #1" in job.prompt) """{"kind": "BUG", "grade": "T1", "decision": "WORK", "hasCriteria": false, "reason": "이유"}""" else LACKING) }.behavior(job) }
        repeat(4) { pass() }

        assertEquals(TriageDecision.NEEDS_CRITERIA, triageOf(1).result?.decision)
        assertEquals(1, tasksOf(2))
        assertTrue(comments.written.any { "이슈의 완료 조건을 알려 주세요." in it && "라벨을 뗀 분을 담당자로 지정하고" in it && "등급 T2" in it }, comments.written.joinToString("\n---\n"))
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
    @DisplayName("모델이 완료 조건이 있는지 답하지 않으면 없는 것으로 보고, 초안 없이 묻는다")
    fun asksWithoutDraft() {
        open(1)
        classifier.answer("""{"kind": "ENHANCEMENT", "grade": "T2", "decision": "WORK", "reason": "이유"}""")
        repeat(3) { pass() }
        assertEquals("이슈의 완료 조건을 알려 주세요.", questionsOf(1).single().content.question)
        assertEquals(emptyList<String>(), questionsOf(1).single().content.options)
        assertEquals(0, tasksOf(1))
    }

    @Test
    @DisplayName("ADE가 등록한 이슈에 완료 조건을 직접 적어 답하면 시작한다")
    fun agentFiledFreeText() {
        issueTracker.closedAuthors += 21 to IssueAuthor(WRITER, "OWNER")
        // 모델은 prompt에 적힌 대로 답한다. 답이 없으면 false와 초안, 담당자가 완료 조건을 적었으면 true다.
        classifier.behavior = { job -> FakeIssueClassifier().apply { answer(if ("# 담당자가 정한 것" in job.prompt) HAVING else LACKING) }.behavior(job) }
        file(1, IssueSource.Work(TaskId.next(), AttemptId("att_21"), number = 21), depth = 1)
        repeat(3) { pass() }
        var minutes = 60L
        repeat(3) {
            reply(1, "완료 조건은 이것으로 합니다. 버튼을 누르면 검색어가 지워진다.", minutes)
            minutes -= 10
            repeat(3) { pass() }
        }
        assertEquals(1, tasksOf(1), "질문 ${questionsOf(1).size}개: " + questionsOf(1).map { "${it.id.label} ${it.status} ${it.content.question} options=${it.content.options}" } + "\n" + comments.written.joinToString("\n---\n"))
    }

    @Test
    @DisplayName("ADE가 등록한 이슈는 모델이 초안을 적지 않아도 1번으로 답해 승인할 수 있다")
    fun agentFiledWithoutDraft() {
        issueTracker.closedAuthors += 21 to IssueAuthor(WRITER, "OWNER")
        classifier.answer(HAVING)
        file(1, IssueSource.Work(TaskId.next(), AttemptId("att_21"), number = 21), depth = 1)
        repeat(3) { pass() }
        reply(1, "1", minutes = 5)
        repeat(4) { pass() }
        assertEquals(1, tasksOf(1), comments.written.joinToString("\n---\n"))
    }

    @Test
    @DisplayName("\"네, 이대로 진행해 주세요\"처럼 글로 승인해도 완료 조건을 결과 댓글에 다시 적는다")
    fun freeTextApproval() {
        open(1)
        classifier.behavior = { job -> FakeIssueClassifier().apply { answer(if ("# 담당자가 정한 것" in job.prompt) HAVING else LACKING) }.behavior(job) }
        repeat(2) { pass() }
        reply(1, "네, 이대로 진행해 주세요.", minutes = 8)
        repeat(4) { pass() }
        assertEquals(1, tasksOf(1))
        val report: String = comments.written.single { "### 분류 결과: 작업 필요" in it }
        assertTrue("- 검색어를 지우는 버튼이 있다." in report, report)
    }

    @Test
    @DisplayName("승인한 뒤 모델이 완료 조건이 없다고 하고 초안을 비워도 시작한다")
    fun approvedButNoDraftAgain() {
        open(1)
        classifier.answer(LACKING)
        repeat(2) { pass() }
        answerInquiry.execute(questionsOf(1).single().id, InquiryChoice.Option(1), viewer)
        classifier.answer(HAVING.replace("true", "false"))
        repeat(IssueTriager.MAX_ATTEMPTS + 2) {
            pass()
            jdbcClient.sql("update issue_triage set next_attempt_at = null where status = 'WAITING'").update()
        }
        assertEquals(1, tasksOf(1), "${triageOf(1).status} ${triageOf(1).failureReason}\n" + comments.written.joinToString("\n---\n"))
    }

    @Test
    @DisplayName("INTENT.md와 어긋나는 이슈에 모델이 선택지를 빠뜨리면 INTENT.md를 지키는 방향을 추천한다")
    fun conflictWithoutOptions() {
        open(1)
        classifier.answer("""{"kind": "ENHANCEMENT", "grade": "T2", "decision": "NEEDS_DECISION", "hasCriteria": true, "criteria": [], "reason": "INTENT.md의 만들지 않는 것에 있는 기능을 요청합니다."}""")
        repeat(2) { pass() }
        val content = questionsOf(1).single().content
        assertFalse("이슈의 내용에 가장 맞는 방향" in content.options[checkNotNull(content.recommended) - 1], content.describe())
    }

    @Test
    @DisplayName("승인한 뒤 다시 분류하기 전에 닫고, 다른 내용으로 고쳐 다시 열면 앞의 승인을 쓰지 않는다")
    fun staleApproval() {
        open(1)
        classifier.answer(LACKING)
        repeat(2) { pass() }
        answerInquiry.execute(questionsOf(1).single().id, InquiryChoice.Option(1), viewer)
        val issue: OpenIssue = checkNotNull(issueTracker.open.remove(1))
        triageNextIssue.execute()
        assertEquals(TriageStatus.CLOSED, triageOf(1).status)
        issueTracker.add(OpenIssue(1, "전혀 다른 기능", issue.author, issue.labels, emptyList(), issue.createdAt))
        classifier.answer(LACKING.replace("검색어를 지우는 버튼이 있다.", "주문을 엑셀로 내려받는다.").replace("버튼을 누르면 목록이 처음으로 돌아온다.", "파일 이름에 날짜가 있다."))
        repeat(4) { pass() }
        assertEquals(0, tasksOf(1), comments.written.joinToString("\n---\n"))
    }

    @Test
    @DisplayName("'분류만'인 프로젝트에서는 GitHub 장애로 확인하지 못해도 완료 조건을 묻지 않는다")
    fun outageInTriageMode() {
        chooseIssueFlow.execute(viewer, project.id, IssueFlowMode.TRIAGE)
        open(1)
        classifier.behavior = { job -> FakeIssueClassifier().apply { answer(LACKING) }.behavior(job).also { issueTracker.brokenIssues += 1 } }
        collectNewIssues.execute()
        triageNextIssue.execute()
        issueTracker.brokenIssues.clear()
        repeat(2) { pass() }
        assertEquals(emptyList<Inquiry>(), questionsOf(1), comments.written.joinToString("\n---\n"))
    }

    @Test
    @DisplayName("사람이 `ade` 라벨을 붙인 T2는 모델이 완료 조건을 답하지 않아도 시작한다")
    fun labeledButModelOmits() {
        open(1)
        issueTracker.label(1, IssueLabel.ADE, WRITER, Instant.now().minusSeconds(5))
        classifier.answer("""{"kind": "BUG", "grade": "T2", "decision": "WORK", "reason": "이유"}""")
        repeat(IssueTriager.MAX_ATTEMPTS + 3) {
            pass()
            jdbcClient.sql("update issue_triage set next_attempt_at = null where status = 'WAITING'").update()
        }
        assertEquals(1, tasksOf(1), "${triageOf(1).status} ${questionsOf(1).map { it.status }}")
    }

    @Test
    @DisplayName("`ade` 라벨을 먼저 붙인 이슈에 방향을 물었으면 답할 때까지 시작하지 않고, 답한 뒤에는 완료 조건을 묻지 않고 시작한다")
    fun decisionThenCriteria() {
        open(1)
        issueTracker.label(1, IssueLabel.ADE, WRITER, Instant.now().minusSeconds(5))
        classifier.behavior = { job -> FakeIssueClassifier().apply { answer(if ("# 담당자가 정한 것" in job.prompt) LACKING else DECIDING) }.behavior(job) }
        repeat(4) { pass() }
        assertEquals(0, tasksOf(1))
        answerInquiry.execute(questionsOf(1).single().id, InquiryChoice.Option(1), viewer)
        repeat(4) { pass() }
        assertEquals(1, tasksOf(1), comments.written.joinToString("\n---\n"))
        assertEquals(1, questionsOf(1).size)
    }

    @Test
    @DisplayName("방향을 답한 뒤 완료 조건도 묻는다. 진행하지 말라는 답이면 시작하지 않는다")
    fun twoQuestionsThenRefusal() {
        open(1)
        classifier.behavior = { job ->
            FakeIssueClassifier().apply {
                answer(if ("하지 않기로 했습니다" in job.prompt) LACKING.replace("WORK", "OUT_OF_SCOPE") else if ("# 담당자가 정한 것" in job.prompt) LACKING else DECIDING)
            }.behavior(job)
        }
        repeat(2) { pass() }
        answerInquiry.execute(questionsOf(1).last().id, InquiryChoice.Option(1), viewer)
        repeat(3) { pass() }
        assertEquals(TriageDecision.NEEDS_CRITERIA, triageOf(1).result?.decision)
        assertTrue("needs-human" in labelsOf(1))
        answerInquiry.execute(questionsOf(1).last().id, InquiryChoice.Text("이 기능은 하지 않기로 했습니다."), viewer)
        repeat(4) { pass() }
        assertEquals(0, tasksOf(1))
        assertEquals(TriageDecision.OUT_OF_SCOPE, triageOf(1).result?.decision)
        assertFalse("ade" in labelsOf(1) || "needs-human" in labelsOf(1), labelsOf(1).toString())
    }

    @Test
    @DisplayName("승인한 뒤 등급을 T3으로 바꾸면 스스로 시작하지 않는다")
    fun raisedGradeAfterApproval() {
        open(1)
        classifier.answer(LACKING)
        repeat(2) { pass() }
        answerInquiry.execute(questionsOf(1).single().id, InquiryChoice.Option(1), viewer)
        issueTracker.open[1] = issueTracker.open.getValue(1).let { OpenIssue(1, it.title, it.author, it.labels + "tier:T3", emptyList(), it.createdAt) }
        repeat(4) { pass() }
        assertEquals(0, tasksOf(1))
        assertFalse("ade" in labelsOf(1))
    }

    @Test
    @DisplayName("라벨이 이미 있어 바로 시작하는 이슈에, 확인한 뒤 완료 조건을 적어 달라고 하지 않는다")
    fun misleadingDraftWhenLabeled() {
        open(1)
        issueTracker.label(1, IssueLabel.ADE, WRITER, Instant.now().minusSeconds(5))
        classifier.answer(LACKING)
        repeat(4) { pass() }
        assertEquals(1, tasksOf(1))
        assertFalse(comments.written.any { "확인한 뒤 완료 조건을 이슈에 적어 주세요" in it }, comments.written.joinToString("\n---\n"))
    }

    @Test
    @DisplayName("번호 다음 줄에 초안에서 뺄 것을 적은 답을 받는다")
    fun approvalWithObjection() {
        open(1)
        classifier.answer(LACKING)
        repeat(2) { pass() }
        reply(1, "1\n마지막 것은 빼 주세요.", minutes = 8)
        repeat(4) { pass() }
        assertEquals(1, tasksOf(1), comments.written.joinToString("\n---\n"))
    }

    @Test
    @DisplayName("번호 다음 줄에 초안의 몇 번째 조건을 뺄지 적은 답도 받는다")
    fun approvalWithNumberedObjection() {
        open(1)
        classifier.answer(LACKING)
        repeat(2) { pass() }
        reply(1, "1\n2번 조건은 빼 주세요.", minutes = 8)
        repeat(4) { pass() }
        assertEquals(1, tasksOf(1), comments.written.joinToString("\n---\n"))
        assertTrue(comments.written.any { "에서 승인):" in it && "답변에 덧붙인 말이 있으면 그 말을 우선합니다." in it })
    }

    @Test
    @DisplayName("GitHub 장애로 확인하지 못했어도 외부인의 이슈에는 완료 조건을 묻지 않는다")
    fun outageForOutsider() {
        open(1, author = IssueAuthor("stranger", "NONE"))
        classifier.behavior = { job -> FakeIssueClassifier().apply { answer(LACKING) }.behavior(job).also { issueTracker.brokenIssues += 1 } }
        collectNewIssues.execute()
        triageNextIssue.execute()
        issueTracker.brokenIssues.clear()
        repeat(2) { pass() }
        assertEquals(emptyList<Inquiry>(), questionsOf(1))
    }

    @Test
    @DisplayName("승인하고 다시 분류하기 전에 `ade` 라벨을 붙여도 한 번만 시작하고 승인한 조건이 남는다")
    fun approvedThenLabeled() {
        open(1)
        classifier.answer(LACKING)
        repeat(2) { pass() }
        answerInquiry.execute(questionsOf(1).single().id, InquiryChoice.Option(1), viewer)
        issueTracker.label(1, IssueLabel.ADE, WRITER, Instant.now().minusSeconds(3))
        startAssignedIssues.execute()
        assertEquals(0, tasksOf(1))
        repeat(4) { pass() }
        assertEquals(1, tasksOf(1))
        assertTrue(comments.written.any { "에서 승인):" in it })
        assertFalse("needs-human" in labelsOf(1))
    }

    @Test
    @DisplayName("ADE가 등록한 이슈에서 방향을 묻는 질문이나 '다시 분류합니다'에 답한 것은 완료 조건의 승인이 아니다")
    fun agentFiledOtherAnswersAreNotApproval() {
        var isBroken = true
        classifier.behavior = { job ->
            FakeIssueClassifier().apply {
                answer(
                    when {
                        "분류할 이슈 #2" in job.prompt && isBroken -> "분류할 수 없습니다."
                        "분류할 이슈 #2" in job.prompt || "# 담당자가 정한 것" in job.prompt -> HAVING
                        else -> DECIDING
                    },
                )
            }.behavior(job)
        }
        fileByAgent(1)
        repeat(3) { pass() }
        answerInquiry.execute(questionsOf(1).single().id, InquiryChoice.Option(1), viewer)
        repeat(4) { pass() }
        assertEquals(0, tasksOf(1), dump(1))
        assertEquals(TriageDecision.NEEDS_CRITERIA, triageOf(1).result?.decision, dump(1))
        assertEquals(listOf(InquiryStatus.ANSWERED, InquiryStatus.OPEN), questionsOf(1).map { it.status })

        fileByAgent(2)
        repeat(IssueTriager.MAX_ATTEMPTS + 2) {
            pass()
            jdbcClient.sql("update issue_triage set next_attempt_at = null where status = 'WAITING'").update()
        }
        assertEquals(TriageStatus.FAILED, triageOf(2).status, dump(2))
        isBroken = false
        answerInquiry.execute(questionsOf(2).single().id, InquiryChoice.Option(1), viewer)
        repeat(4) { pass() }
        assertEquals(0, tasksOf(2), dump(2))
        assertEquals(TriageDecision.NEEDS_CRITERIA, triageOf(2).result?.decision, dump(2))
    }

    @Test
    @DisplayName("ADE가 등록한 이슈에서 쓰기 권한이 없는 사람이 needs-human 라벨을 떼어도 승인되지 않는다")
    fun agentFiledNonWriterRemovesLabel() {
        fileByAgent(1)
        classifier.answer(HAVING)
        repeat(3) { pass() }
        assertTrue("needs-human" in labelsOf(1), dump(1))
        jdbcClient.sql("update reply set sent_at = sent_at - interval 10 minute").update()
        issueTracker.unlabel(1, IssueLabel.NEEDS_HUMAN, "stranger", at = Instant.now().minusSeconds(150))
        repeat(4) { pass() }
        assertEquals(0, tasksOf(1), dump(1))
        assertEquals(listOf(InquiryStatus.OPEN), questionsOf(1).map { it.status }, dump(1))
        assertEquals(TriageDecision.NEEDS_CRITERIA, triageOf(1).result?.decision)
    }

    @Test
    @DisplayName("ADE가 등록한 이슈에서 승인한 뒤 닫았다가 다시 열면 앞의 승인을 쓰지 않고 다시 묻는다")
    fun agentFiledRevivalDropsApproval() {
        fileByAgent(1)
        classifier.answer(HAVING)
        repeat(3) { pass() }
        answerInquiry.execute(questionsOf(1).single().id, InquiryChoice.Option(1), viewer)
        val issue: OpenIssue = checkNotNull(issueTracker.open.remove(1))
        triageNextIssue.execute()
        assertEquals(TriageStatus.CLOSED, triageOf(1).status)
        issueTracker.add(OpenIssue(1, "전혀 다른 기능", issue.author, emptySet(), emptyList(), issue.createdAt))
        repeat(4) { pass() }
        assertEquals(0, tasksOf(1), dump(1))
        assertEquals(TriageDecision.NEEDS_CRITERIA, triageOf(1).result?.decision, dump(1))
        assertEquals(InquiryStatus.OPEN, questionsOf(1).last().status, dump(1))
    }

    @Test
    @DisplayName("다시 연 뒤에 새로 받은 승인은 쓰고, 결과 댓글에는 새 초안만 적는다")
    fun freshApprovalAfterRevival() {
        open(1)
        classifier.answer(LACKING)
        repeat(2) { pass() }
        answerInquiry.execute(questionsOf(1).single().id, InquiryChoice.Option(1), viewer)
        val issue: OpenIssue = checkNotNull(issueTracker.open.remove(1))
        triageNextIssue.execute()
        assertEquals(TriageStatus.CLOSED, triageOf(1).status)
        issueTracker.add(OpenIssue(1, "전혀 다른 기능", issue.author, emptySet(), emptyList(), issue.createdAt))
        classifier.answer(LACKING.replace("검색어를 지우는 버튼이 있다.", "주문을 엑셀로 내려받는다.").replace("버튼을 누르면 목록이 처음으로 돌아온다.", "파일 이름에 날짜가 있다."))
        repeat(3) { pass() }
        assertEquals(listOf(InquiryStatus.ANSWERED, InquiryStatus.OPEN), questionsOf(1).map { it.status }, dump(1))
        answerInquiry.execute(questionsOf(1).last().id, InquiryChoice.Option(1), viewer)
        repeat(4) { pass() }
        assertEquals(1, tasksOf(1), dump(1))
        val report: String = comments.written.single { "### 분류 결과: 작업 필요" in it }
        assertTrue("완료 조건(${questionsOf(1).last().id.label}에서 승인):\n\n- 주문을 엑셀로 내려받는다.\n- 파일 이름에 날짜가 있다." in report, report)
        assertFalse("검색어를 지우는 버튼이 있다." in report, report)
    }

    @Test
    @DisplayName("완료 조건이 없다고 분류한 T2는, 라벨을 붙이기 전에 '분류만'을 '바로 시작'으로 바꾸거나 담당자를 빼거나 등급을 T3에서 T2로 낮춰도 스스로 시작하지 않는다")
    fun doesNotSelfStartAfterChanges() {
        classifier.behavior = { job -> FakeIssueClassifier().apply { answer(if ("분류할 이슈 #3" in job.prompt) LACKING.replace("T2", "T3") else LACKING) }.behavior(job) }
        chooseIssueFlow.execute(viewer, project.id, IssueFlowMode.TRIAGE)
        open(1)
        collectNewIssues.execute()
        triageNextIssue.execute()
        jdbcClient.sql("update issue_triage set labeled_at = null where issue_number = 1").update()
        chooseIssueFlow.execute(viewer, project.id, IssueFlowMode.AUTO)
        repeat(3) { pass() }

        open(2, assignees = listOf(WRITER))
        collectNewIssues.execute()
        triageNextIssue.execute()
        jdbcClient.sql("update issue_triage set labeled_at = null where issue_number = 2").update()
        issueTracker.open[2] = issueTracker.open.getValue(2).let { OpenIssue(2, it.title, it.author, it.labels, emptyList(), it.createdAt) }
        repeat(3) { pass() }

        open(3)
        collectNewIssues.execute()
        triageNextIssue.execute()
        assertTrue("tier:T3" in labelsOf(3), labelsOf(3).toString())
        jdbcClient.sql("update issue_triage set labeled_at = null where issue_number = 3").update()
        issueTracker.open[3] = issueTracker.open.getValue(3).let { OpenIssue(3, it.title, it.author, setOf("enhancement", "tier:T2"), emptyList(), it.createdAt) }
        repeat(3) { pass() }

        assertEquals(listOf(0, 0, 0), (1..3).map { tasksOf(it) }, (1..3).joinToString("\n") { dump(it) })
        assertEquals(emptyList<Int>(), (1..3).filter { "ade" in labelsOf(it) }, (1..3).joinToString("\n") { dump(it) })
    }

    @Test
    @DisplayName("INTENT.md가 없는 저장소에서는 ADE가 등록한 이슈도 묻지 않고 시작하고, 방향을 물을 때의 기본 선택지도 전과 같다")
    fun noIntentRegression() {
        issueTracker.intent = null
        fileByAgent(1)
        classifier.behavior = { job ->
            FakeIssueClassifier().apply {
                answer(if ("분류할 이슈 #1" in job.prompt) HAVING else """{"kind": "ENHANCEMENT", "grade": "T2", "decision": "NEEDS_DECISION", "reason": "두 방향이 있습니다."}""")
            }.behavior(job)
        }
        repeat(3) { pass() }
        assertEquals(1, tasksOf(1), dump(1))
        assertEquals(emptyList<Inquiry>(), questionsOf(1))

        open(2)
        repeat(3) { pass() }
        assertEquals(listOf("이슈의 내용에 가장 맞는 방향을 ADE가 골라 진행합니다."), questionsOf(2).single().content.options)
        assertFalse(classifier.jobs.any { "INTENT.md" in it.prompt || "hasCriteria" in it.prompt || "criteria" in it.prompt || "ADE가 작업하다가 등록했습니다" in it.prompt })
        assertFalse(comments.written.any { "완료 조건" in it }, comments.written.joinToString("\n---\n"))
        assertFalse(triageOf(1).result!!.lacksCriteria)
    }

    @Test
    @DisplayName("초안이 틀렸다며 다른 완료 조건을 글로 답하면, 결과 댓글에 답변을 함께 적고 답변을 따른다고 알린다")
    fun restatesAnswer() {
        open(1)
        classifier.behavior = { job -> FakeIssueClassifier().apply { answer(if ("# 담당자가 정한 것" in job.prompt) HAVING else LACKING) }.behavior(job) }
        repeat(2) { pass() }
        reply(1, "초안은 모두 틀렸습니다. 주문 목록을 엑셀로 내려받을 수 있으면 됩니다.", minutes = 8)
        repeat(4) { pass() }
        assertEquals(1, tasksOf(1), dump(1))
        val report: String = comments.written.single { "### 분류 결과: 작업 필요" in it }
        assertTrue("답변이 질문할 때의 초안과 다르면 답변을 따릅니다." in report && "> 초안은 모두 틀렸습니다. 주문 목록을 엑셀로 내려받을 수 있으면 됩니다." in report, report)
    }

    @Test
    @DisplayName("승인한 뒤 닫고, 본문에 완료 조건을 적어 다시 열면 묻지 않고 시작한다. 결과 댓글에 앞의 초안을 승인한 것으로 적지 않는다")
    fun revivedWithCriteriaInBody() {
        open(1)
        classifier.answer(LACKING)
        repeat(2) { pass() }
        answerInquiry.execute(questionsOf(1).single().id, InquiryChoice.Option(1), viewer)
        val issue: OpenIssue = checkNotNull(issueTracker.open.remove(1))
        triageNextIssue.execute()
        assertEquals(TriageStatus.CLOSED, triageOf(1).status)
        issueTracker.add(OpenIssue(1, "전혀 다른 기능", issue.author, emptySet(), emptyList(), issue.createdAt))
        classifier.answer(HAVING)
        repeat(4) { pass() }
        assertEquals(1, tasksOf(1), dump(1))
        val report: String = comments.written.single { "### 분류 결과: 작업 필요" in it }
        assertFalse("에서 승인" in report || "검색어를 지우는 버튼이 있다." in report || "답변에서 정한 대로" in report, report)
        assertFalse("# 담당자가 정한 것" in classifier.jobs.last().prompt, classifier.jobs.last().prompt)
    }

    private fun fileByAgent(number: Int) {
        issueTracker.closedAuthors += 21 to IssueAuthor(WRITER, "OWNER")
        file(number, IssueSource.Work(TaskId.next(), AttemptId("att_21"), number = 21), depth = 1)
    }

    private fun dump(number: Int): String = "이슈 #$number: 작업 ${tasksOf(number)}개, 라벨 ${labelsOf(number)}, 분류 ${triageOf(number).status} ${triageOf(number).result?.decision} lacks=${triageOf(number).result?.lacksCriteria}\n" +
        "질문: " + questionsOf(number).map { "${it.id.label} ${it.status} '${it.content.question}' options=${it.content.options} answer=${it.answer?.text}" } + "\n" + comments.written.joinToString("\n---\n") + "\n"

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
        private const val DECIDING = """{"kind": "ENHANCEMENT", "grade": "T2", "decision": "NEEDS_DECISION", "hasCriteria": false, "criteria": [], "options": ["가", "나"], "reason": "INTENT.md와 어긋납니다."}"""
    }
}
