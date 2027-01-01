package com.ade.application

import com.ade.ProjectAppTest
import com.ade.TestGoals
import com.ade.domain.CiStatus
import com.ade.domain.Inquiry
import com.ade.domain.InquiryChoice
import com.ade.domain.InquiryContent
import com.ade.domain.InquiryDesk
import com.ade.domain.InquiryDraft
import com.ade.domain.InquirySubject
import com.ade.domain.IssueAuthor
import com.ade.domain.IssueLabel
import com.ade.domain.MergeGrade
import com.ade.domain.PostedComment
import com.ade.domain.Project
import com.ade.domain.ProjectState
import com.ade.domain.PullRequestSnapshot
import com.ade.domain.PullRequestState
import com.ade.domain.Remark
import com.ade.domain.RemarkedLine
import com.ade.domain.ReviewFixStarter
import com.ade.domain.ReviewState
import com.ade.domain.SubmittedReview
import com.ade.domain.TaskId
import com.ade.storage.InquiryRepository
import com.ade.storage.TaskFixRepository
import com.ade.storage.TaskRepository
import com.ade.testAgent
import java.time.Instant
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.context.annotation.Import
import org.springframework.transaction.support.TransactionTemplate

// 답변으로 읽은 Request changes 리뷰만 수정 요청에서 빼는지 본다(#418). AnswerByLabelFlowTest의 "GitHub 리뷰로 답한 경우"와 같은 방법으로 만든다.
// 기대값은 "agent에 답으로 넘기지 않은 수정 요청은 빠뜨리지 않는다"와 "답으로 넘긴 글은 다시 고치지 않는다"다.
@Import(TestGoals::class)
class FixAfterReviewAnswerTest(
    @param:Autowired private val keepNeedsHumanLabels: KeepNeedsHumanLabels,
    @param:Autowired private val sendReplies: SendReplies,
    @param:Autowired private val answerInquiry: AnswerInquiry,
    @param:Autowired private val submitIssueRequests: SubmitIssueRequests,
    @param:Autowired private val registerAgent: RegisterAgent,
    @param:Autowired private val inquiryDesk: InquiryDesk,
    @param:Autowired private val inquiryRepository: InquiryRepository,
    @param:Autowired private val transactionTemplate: TransactionTemplate,
    @param:Autowired private val goals: TestGoals,
    @param:Autowired private val reviewFixStarter: ReviewFixStarter,
    @param:Autowired private val taskRepository: TaskRepository,
    @param:Autowired private val taskFixRepository: TaskFixRepository,
) : ProjectAppTest() {
    private lateinit var project: Project
    private var written = 0
    private var inserted = 0

    @BeforeEach
    fun turnOn() {
        clean()
        registerAgent.execute(testAgent())
        jdbcClient.sql("update project set state = 'PAUSED' where state = 'READY'").update()
        project = createProject(ProjectState.READY)
        issueTracker.writers += listOf("kim", "owner")
    }

    @AfterEach
    fun clean() {
        goals.clean()
        listOf("needs_human_label", "issue_request", "issue_watch", "issue_assignment", "issue_triage", "project_issue_flow", "issue_title", "reply", "restored_task", "restoration", "auto_merge", "project_auto_merge", "pull_request", "task_fix", "task_prior", "task", "agent_version", "agent")
            .forEach { jdbcClient.sql("delete from $it").update() }
    }

    // ---- A. 답에 들어 있는 글과 같은 글로 나중에 다시 요청한 경우

    @Test
    @DisplayName("Request changes로 답한 뒤 작업이 끝났는데 반영되지 않아, 한 시간 뒤 같은 문장으로 Request changes를 다시 남기면 고친다")
    fun fixesSameWordsRequestedAgainLater() {
        val question: Inquiry = askOnTrackedPullRequest(askedAgo = 600)
        review("테스트를 추가해 주세요.", id = 9, at = Instant.now().minusSeconds(300))
        unlabelByOwner()
        keep()
        assertEquals("null 테스트를 추가해 주세요.", describe(find(question)), lastComment())
        assertEquals("false []", fix(question), "답으로 읽은 리뷰는 다시 고치지 않는다")
        // agent가 테스트를 추가하지 않았다. 사람이 PR을 다시 보고 같은 말로 새 리뷰를 제출한다.
        review("테스트를 추가해 주세요.", id = 10, at = Instant.now().plusSeconds(3600))
        assertEquals("true [REVIEW]", fix(question), "답한 지 한 시간 뒤에 새로 제출한 Request changes다")
    }

    @Test
    @DisplayName("다른 사람이 댓글로 답한 뒤, 운영자가 답에 들어 있는 문장과 같은 글로 Request changes를 남기면 고친다")
    fun fixesWordsOfSomeoneElsesAnswer() {
        val question: Inquiry = askOnTrackedPullRequest(askedAgo = 600)
        sayOnPullRequest("2\n테스트도 추가해 주세요.", by = IssueAuthor("kim", "COLLABORATOR"), at = Instant.now().minusSeconds(300))
        issueTracker.unlabel(30, IssueLabel.NEEDS_HUMAN, "kim")
        keep()
        assertEquals("2 저것\n덧붙인 말: 테스트도 추가해 주세요.", describe(find(question)), lastComment())
        assertEquals("false []", fix(question))
        review("테스트도 추가해 주세요.", id = 10, at = Instant.now().plusSeconds(3600))
        assertEquals("true [REVIEW]", fix(question), "운영자가 나중에 직접 남긴 Request changes다")
    }

    @Test
    @DisplayName("선택지를 골라 답한 뒤, 나중에 남긴 짧은 Request changes가 고른 선택지의 글에 들어 있는 말이어도 고친다")
    fun fixesShortRequestContainedInOption() {
        val question: Inquiry = askOnTrackedPullRequest(askedAgo = 600, options = listOf("기존 화면을 유지합니다", "로그인 화면을 새로 만듭니다"))
        sayOnPullRequest("2", at = Instant.now().minusSeconds(300))
        unlabelByOwner()
        keep()
        assertEquals("2 로그인 화면을 새로 만듭니다", describe(find(question)), lastComment())
        assertEquals("false []", fix(question))
        review("로그인 화면", id = 10, at = Instant.now().plusSeconds(3600))
        assertEquals("true [REVIEW]", fix(question), "나중에 남긴 Request changes다")
    }

    // ---- B. 답으로 받지 않은 리뷰(거절한 뒤 댓글로 다시 답한 경우)

    @Test
    @DisplayName("2000자가 넘는 Request changes는 답으로 받지 않고 다시 쓰라고 했다. 댓글로 '2'만 다시 답했으면, 그 리뷰는 agent에 넘기지 않았으므로 이어서 고친다")
    fun fixesLongReviewRefusedAsAnswer() {
        val question: Inquiry = askOnTrackedPullRequest(askedAgo = 900)
        review("버튼 색을 파란색으로 바꿔 주세요. " + "설명 ".repeat(700), id = 9, at = Instant.now().minusSeconds(600))
        issueTracker.unlabel(30, IssueLabel.NEEDS_HUMAN, "owner", userId = OPERATOR, at = Instant.now().minusSeconds(500))
        keep()
        assertTrue(find(question).isOpen && "2000자까지" in lastComment(), "${describe(find(question))} / ${lastComment()}")
        sayOnPullRequest("2", at = Instant.now().minusSeconds(100))
        issueTracker.unlabel(30, IssueLabel.NEEDS_HUMAN, "owner", userId = OPERATOR, at = Instant.now().minusSeconds(50))
        keep()
        assertEquals("2 저것", describe(find(question)), lastComment())
        assertEquals("true [REVIEW]", fix(question), "리뷰의 글은 답에 없다. 저장된 답: ${describe(find(question))}")
    }

    @Test
    @DisplayName("나중에 답하겠다고 적은 Request changes는 답으로 받지 않았다. 댓글로 다시 답했으면, 그 리뷰의 수정 요청은 이어서 고친다")
    fun fixesDeferringReviewRefusedAsAnswer() {
        val question: Inquiry = askOnTrackedPullRequest(askedAgo = 900)
        review("버튼 색을 파란색으로 바꿔 주세요. 질문은 확인해 보고 답변드리겠습니다.", id = 9, at = Instant.now().minusSeconds(600))
        issueTracker.unlabel(30, IssueLabel.NEEDS_HUMAN, "owner", userId = OPERATOR, at = Instant.now().minusSeconds(500))
        keep()
        assertTrue(find(question).isOpen && "나중에 답변하겠다는 댓글만" in lastComment(), "${describe(find(question))} / ${lastComment()}")
        sayOnPullRequest("2", at = Instant.now().minusSeconds(100))
        issueTracker.unlabel(30, IssueLabel.NEEDS_HUMAN, "owner", userId = OPERATOR, at = Instant.now().minusSeconds(50))
        keep()
        assertEquals("2 저것", describe(find(question)), lastComment())
        assertEquals("true [REVIEW]", fix(question), "리뷰의 글은 답에 없다. 저장된 답: ${describe(find(question))}")
    }

    @Test
    @DisplayName("질문이 둘일 때 번호 없이 쓴 Request changes는 어느 질문의 답인지 몰라 받지 않았다. 댓글로 질문마다 번호를 골라 다시 답했으면, 그 리뷰의 수정 요청은 이어서 고친다")
    fun fixesReviewRefusedAmongTwoQuestions() {
        val first: Inquiry = askOnTrackedPullRequest(askedAgo = 900)
        val second: Inquiry = ask(first.subject, 30, recommended = 1)
        jdbcClient.sql("update reply r join inquiry q on q.asked_at = r.created_at set r.created_at = r.created_at - interval 900 second, r.sent_at = r.sent_at - interval 900 second, q.asked_at = q.asked_at - interval 900 second where q.id = ?").param(second.id.value).update()
        review("버튼 색을 파란색으로 바꿔 주세요.", id = 9, at = Instant.now().minusSeconds(600))
        issueTracker.unlabel(30, IssueLabel.NEEDS_HUMAN, "owner", userId = OPERATOR, at = Instant.now().minusSeconds(500))
        keep()
        assertTrue(find(first).isOpen && find(second).isOpen && "어느 질문에 대한 답변인지" in lastComment(), "${describe(find(first))} / ${describe(find(second))} / ${lastComment()}")
        sayOnPullRequest("${first.id.label} 2\n${second.id.label} 1", at = Instant.now().minusSeconds(100))
        issueTracker.unlabel(30, IssueLabel.NEEDS_HUMAN, "owner", userId = OPERATOR, at = Instant.now().minusSeconds(50))
        keep()
        assertEquals("2 저것 / 1 이것", "${describe(find(first))} / ${describe(find(second))}", lastComment())
        assertEquals("true [REVIEW]", fix(first), "리뷰의 글은 어느 답에도 없다")
    }

    @Test
    @DisplayName("이미 끝난 질문의 번호를 적은 Request changes는 답에 반영하지 않았다고 알렸다. 그 리뷰의 수정 요청은 이어서 고친다")
    fun fixesReviewOmittedAsLate() {
        val (first: Inquiry, second: Inquiry) = askAfterAnsweredOnScreen()
        review("${first.id.label} 대신 버튼 색을 파란색으로 바꿔 주세요.", id = 9, at = Instant.now().minusSeconds(300))
        sayOnPullRequest("2", at = Instant.now().minusSeconds(100))
        unlabelByOwner()
        keep()
        assertEquals("2 저것", describe(find(second)), lastComment())
        assertTrue("반영하지 않았습니다" in lastComment(), lastComment())
        assertEquals("true [REVIEW]", fix(second), "리뷰의 글은 답에 없다")
    }

    // ---- C. 답을 읽는 사이에 제출한 리뷰

    @Test
    @DisplayName("서버의 시계가 GitHub보다 20초 빠를 때, 답을 읽은 직후에 제출한 Request changes도 빠뜨리지 않는다")
    fun fixesReviewSubmittedWhileReading() {
        val question: Inquiry = askOnTrackedPullRequest(askedAgo = 600)
        sayOnPullRequest("2", at = Instant.now().minusSeconds(300))
        unlabelByOwner()
        var isAdded = false
        // 댓글을 모두 읽은 뒤에 리뷰가 제출됐다. GitHub의 시각으로는 서버가 답을 저장한 때보다 20초 앞이다.
        comments.onRead = { if (!isAdded) review("버튼 색을 파란색으로 바꿔 주세요.", id = 11, at = Instant.now().minusSeconds(20)).also { isAdded = true } }
        keep()
        comments.onRead = {}
        assertEquals("2 저것", describe(find(question)), lastComment())
        assertEquals("true [REVIEW]", fix(question), "읽은 뒤에 제출해 답에 없는 리뷰다")
    }

    // ---- D. /ade 명령어로 답했지만 라벨 쪽이 먼저 읽은 경우

    @Test
    @DisplayName("Request changes로 답한 뒤, 나중에 다른 내용으로 남긴 Request changes는 고친다")
    fun fixesLaterReviewOfSamePerson() {
        val question: Inquiry = askOnTrackedPullRequest(askedAgo = 600)
        review("2\n버튼 색은 그대로 둡니다.", id = 9, at = Instant.now().minusSeconds(300))
        unlabelByOwner()
        keep()
        assertEquals("false []", fix(question))
        review("에러 문구도 한국어로 바꿔 주세요.", id = 10, at = Instant.now().plusSeconds(3600))
        assertEquals("true [REVIEW]", fix(question))
    }

    @Test
    @DisplayName("첫 질문에 댓글로 답한 뒤 남긴 Request changes는, 둘째 질문에 댓글로 답해도 수정 요청으로 남는다")
    fun fixesReviewBetweenTwoQuestions() {
        val first: Inquiry = askOnTrackedPullRequest(askedAgo = 600)
        sayOnPullRequest("2", at = Instant.now().minusSeconds(550))
        unlabelByOwner()
        keep()
        assertEquals("2 저것", describe(find(first)), lastComment())
        // 첫 질문은 1800초 전에 묻고 1500초 전에 답했다. 둘째 질문은 600초 전에 물었다.
        jdbcClient.sql("update reply set created_at = created_at - interval 1200 second, sent_at = sent_at - interval 1200 second").update()
        jdbcClient.sql("update inquiry set asked_at = asked_at - interval 1200 second, closed_at = closed_at - interval 1500 second").update()
        val taskId: TaskId = (first.subject as InquirySubject.OfTask).taskId
        jdbcClient.sql("update task set status = 'ASKED' where id = ?").param(taskId.value).update()
        val second: Inquiry = ask(InquirySubject.OfTask(taskId), 30, recommended = 1)
        jdbcClient.sql("update reply r join inquiry q on q.asked_at = r.created_at set r.created_at = r.created_at - interval 600 second, r.sent_at = r.sent_at - interval 600 second, q.asked_at = q.asked_at - interval 600 second where q.id = ?").param(second.id.value).update()
        // 첫 답과 둘째 질문 사이에 남긴 수정 요청이다.
        review("버튼 색을 파란색으로 바꿔 주세요.", id = 9, at = Instant.now().minusSeconds(1000))
        sayOnPullRequest("1", at = Instant.now().minusSeconds(100))
        unlabelByOwner()
        keep()
        assertEquals("1 이것", describe(find(second)), lastComment())
        assertEquals("true [REVIEW]", fix(second))
    }

    @Test
    @DisplayName("다른 사람이 라벨을 떼어 답했고 운영자의 Request changes는 그 답에 들어가지 않았으면, 운영자의 리뷰는 수정 요청으로 남는다")
    fun fixesOperatorReviewBeforeSomeoneElsesChoice() {
        val question: Inquiry = askOnTrackedPullRequest(askedAgo = 600)
        review("버튼 색을 파란색으로 바꿔 주세요.", id = 9, at = Instant.now().minusSeconds(300))
        sayOnPullRequest("2", by = IssueAuthor("kim", "COLLABORATOR"), at = Instant.now().minusSeconds(200))
        issueTracker.unlabel(30, IssueLabel.NEEDS_HUMAN, "kim")
        keep()
        assertEquals("2 저것", describe(find(question)), lastComment())
        assertEquals("true [REVIEW]", fix(question))
    }

    @Test
    @DisplayName("Request changes로 답한 리뷰를 화면에서 먼저 답한 질문 옆에 남긴 것이면(라벨을 떼기 전에 화면에서 답함) 고친다")
    fun fixesReviewWhenScreenAnswersFirst() {
        val question: Inquiry = askOnTrackedPullRequest(askedAgo = 600)
        review("2\n버튼 색을 파란색으로 바꿔 주세요.", id = 9, at = Instant.now().minusSeconds(300))
        answerInquiry.execute(question.id, InquiryChoice.Option(1), viewer)
        unlabelByOwner()
        keep()
        assertEquals("1 이것", describe(find(question)), lastComment())
        assertEquals("true [REVIEW]", fix(question))
    }

    // ---- E. 리뷰의 일부만 답에 넣은 경우

    @Test
    @DisplayName("이미 끝난 질문의 번호로 적은 수정 요청과 열린 질문의 답을 한 Request changes에 함께 적었으면, 답에 넣지 않은 부분이 있으므로 이어서 고친다")
    fun fixesReviewPartlyOmittedAsLate() {
        val (first: Inquiry, second: Inquiry) = askAfterAnsweredOnScreen()
        review("${first.id.label} 버튼 색을 파란색으로 바꿔 주세요.\n${second.id.label} 2", id = 9, at = Instant.now().minusSeconds(300))
        unlabelByOwner()
        keep()
        assertEquals("2 저것", describe(find(second)), lastComment())
        assertTrue("반영하지 않았습니다" in lastComment(), lastComment())
        assertEquals("true [REVIEW]", fix(second), "끝난 질문의 번호로 적은 요청은 답에 없다")
    }

    @Test
    @DisplayName("질문 둘에 한 Request changes로 답했는데 라벨을 떼기 전에 하나를 화면에서 답했으면, 그 질문에 적은 글은 답에 없으므로 이어서 고친다")
    fun fixesReviewWhenOneOfTwoAnsweredOnScreen() {
        val (first: Inquiry, second: Inquiry) = askTwo()
        review("${first.id.label} 2\n버튼 색을 파란색으로 바꿔 주세요.\n${second.id.label} 1", id = 9, at = Instant.now().minusSeconds(300))
        answerInquiry.execute(first.id, InquiryChoice.Option(1), viewer)
        unlabelByOwner()
        keep()
        assertEquals("1 이것 / 1 이것", "${describe(find(first))} / ${describe(find(second))}", lastComment())
        assertEquals("true [REVIEW]", fix(second), "화면에서 먼저 답한 질문에 적은 글은 어느 답에도 없다")
    }

    @Test
    @DisplayName("질문 둘에 한 Request changes로 답했는데 하나만 받고 나머지는 댓글로 다시 답했으면, 받지 않은 부분은 답에 없으므로 이어서 고친다")
    fun fixesReviewPartlyRefused() {
        val (first: Inquiry, second: Inquiry) = askTwo()
        review("${first.id.label} 2\n${second.id.label} 3\n버튼 색을 파란색으로 바꿔 주세요.", id = 9, at = Instant.now().minusSeconds(600))
        issueTracker.unlabel(30, IssueLabel.NEEDS_HUMAN, "owner", userId = OPERATOR, at = Instant.now().minusSeconds(500))
        keep()
        assertTrue(!find(first).isOpen && find(second).isOpen && "1번부터 2번까지" in lastComment(), "${describe(find(first))} / ${describe(find(second))} / ${lastComment()}")
        sayOnPullRequest("1", at = Instant.now().minusSeconds(100))
        issueTracker.unlabel(30, IssueLabel.NEEDS_HUMAN, "owner", userId = OPERATOR, at = Instant.now().minusSeconds(50))
        keep()
        assertEquals("2 저것 / 1 이것", "${describe(find(first))} / ${describe(find(second))}", lastComment())
        assertEquals("true [REVIEW]", fix(first), "받지 않은 질문에 적은 글은 어느 답에도 없다")
    }

    @Test
    @DisplayName("질문 둘에 한 Request changes로 모두 답했으면 리뷰 전체가 답이므로 다시 고치지 않는다")
    fun doesNotFixReviewAnsweringTwoQuestions() {
        val (first: Inquiry, second: Inquiry) = askTwo()
        review("${first.id.label} 2\n${second.id.label} 1\n테스트도 추가해 주세요.", id = 9, at = Instant.now().minusSeconds(300))
        unlabelByOwner()
        keep()
        assertEquals("2 저것 / 1 이것\n덧붙인 말: 테스트도 추가해 주세요.", "${describe(find(first))} / ${describe(find(second))}", lastComment())
        assertEquals("false []", fix(first), "두 질문의 답이 모두 이 리뷰다")
    }

    @Test
    @DisplayName("답하면서 이미 끝난 질문을 가리키기만 했으면(\"Q11과 같은 방식으로\") 그 줄도 답에 들어갔으므로 다시 고치지 않는다")
    fun doesNotFixReviewReferringToEndedQuestion() {
        val (first: Inquiry, second: Inquiry) = askAfterAnsweredOnScreen()
        review("${second.id.label} 2\n${first.id.label}과 같은 방식으로 해 주세요.", id = 9, at = Instant.now().minusSeconds(300))
        unlabelByOwner()
        keep()
        assertEquals("2 저것\n덧붙인 말: ${first.id.label}과 같은 방식으로 해 주세요.", describe(find(second)), lastComment())
        assertEquals("false []", fix(second), "끝난 질문을 가리킨 줄은 열린 질문의 답에 들어 있다")
    }

    @Test
    @DisplayName("질문이 둘일 때 번호 없이 고른 글과 요청을 맨 앞에 적고 한 질문에만 번호로 답했으면, 앞의 글은 어느 답에도 없으므로 이어서 고친다")
    fun fixesReviewWithUnclearLead() {
        val (first: Inquiry, second: Inquiry) = askTwo()
        review("2\n버튼 색을 파란색으로 바꿔 주세요.\n${first.id.label} 1", id = 9, at = Instant.now().minusSeconds(600))
        issueTracker.unlabel(30, IssueLabel.NEEDS_HUMAN, "owner", userId = OPERATOR, at = Instant.now().minusSeconds(500))
        keep()
        assertTrue(find(second).isOpen && "어느 질문에 대한 답변인지" in lastComment(), "${describe(find(first))} / ${describe(find(second))} / ${lastComment()}")
        assertEquals("1 이것", describe(find(first)), "번호 없이 고른 글은 어느 질문의 것인지 몰라 넣지 않는다")
        sayOnPullRequest("2", at = Instant.now().minusSeconds(100))
        issueTracker.unlabel(30, IssueLabel.NEEDS_HUMAN, "owner", userId = OPERATOR, at = Instant.now().minusSeconds(50))
        keep()
        assertEquals("1 이것 / 2 저것", "${describe(find(first))} / ${describe(find(second))}", lastComment())
        assertEquals("true [REVIEW]", fix(first), "번호 없이 고르며 적은 요청은 어느 답에도 없다")
    }

    @Test
    @DisplayName("질문 둘에 번호로 답하고 그 앞에 번호 없이 조건을 적었으면, 조건은 두 답에 모두 들어갔으므로 다시 고치지 않는다")
    fun doesNotFixReviewWithConditionBeforeAnswers() {
        val (first: Inquiry, second: Inquiry) = askTwo()
        review("테스트도 추가해 주세요.\n${first.id.label} 2\n${second.id.label} 1", id = 9, at = Instant.now().minusSeconds(300))
        unlabelByOwner()
        keep()
        assertEquals("2 저것\n덧붙인 말: 테스트도 추가해 주세요. / 1 이것\n덧붙인 말: 테스트도 추가해 주세요.", "${describe(find(first))} / ${describe(find(second))}", lastComment())
        assertEquals("false []", fix(first), "앞에 적은 조건은 두 질문의 답에 들어 있다")
    }

    // ---- 도구

    @Test
    @DisplayName("조건만 적은 Request changes 뒤에 댓글로 번호를 골랐으면, 답의 주소는 댓글이라 리뷰는 이어서 고친다. 빠뜨리는 것보다 두 번 고치는 쪽을 택했다(#423)")
    fun fixesReviewReadBesideChoosingComment() {
        val question: Inquiry = askOnTrackedPullRequest(askedAgo = 600)
        review("버튼 색은 그대로 둡니다.", id = 9, at = Instant.now().minusSeconds(300))
        sayOnPullRequest("2")
        unlabelByOwner()
        keep()
        assertEquals("2 저것\n덧붙인 말: 버튼 색은 그대로 둡니다.", describe(find(question)), lastComment())
        assertEquals("true [REVIEW]", fix(question))
    }

    private fun unlabelByOwner() = issueTracker.unlabel(30, IssueLabel.NEEDS_HUMAN, "owner", userId = OPERATOR)

    private fun sayOnPullRequest(text: String, by: IssueAuthor = IssueAuthor("owner", "OWNER", OPERATOR), at: Instant = Instant.now()) {
        written++
        comments.posted += PostedComment(30, isPullRequest = true, Remark("https://github.test/issues/30#issuecomment-$written", by, text, at), at)
        comments.remarks += comments.posted.last().remark
    }

    private fun askOnTrackedPullRequest(askedAgo: Long = 0, options: List<String> = listOf("이것", "저것")): Inquiry {
        issueTracker.pullRequests[30] = emptySet()
        val taskId = TaskId(testProjects.insertTask(project, "ASKED", issue = ++inserted))
        return ask(InquirySubject.OfTask(taskId), 30, recommended = 1, options).also {
            val at: Instant = Instant.now().minusSeconds(askedAgo)
            comments.posted += PostedComment(30, isPullRequest = true, Remark("https://github.test/pull/30#issuecomment-q", IssueAuthor("ade[bot]", "NONE"), comments.written.first(), at), at)
            jdbcClient.sql("update reply r join inquiry q on q.asked_at = r.created_at set r.created_at = r.created_at - interval ? second, r.sent_at = r.sent_at - interval ? second, q.asked_at = q.asked_at - interval ? second").params(askedAgo, askedAgo, askedAgo).update()
            jdbcClient.sql("insert into pull_request (task_id, pr_number, state, person_commits, opened_at) values (?, 30, 'OPEN', 0, utc_timestamp(6) - interval 3 hour)").param(taskId.value).update()
            jdbcClient.sql("update task set pr_url = 'https://github.test/pull/30' where id = ?").param(taskId.value).update()
        }
    }

    // 첫 질문은 1800초 전에 묻고 1500초 전에 화면에서 답했다. 둘째 질문은 600초 전에 물었고 열려 있다.
    private fun askAfterAnsweredOnScreen(): Pair<Inquiry, Inquiry> {
        val first: Inquiry = askOnTrackedPullRequest(askedAgo = 600)
        answerInquiry.execute(first.id, InquiryChoice.Option(1), viewer)
        keep()
        jdbcClient.sql("update reply set created_at = created_at - interval 1200 second, sent_at = sent_at - interval 1200 second").update()
        jdbcClient.sql("update inquiry set asked_at = asked_at - interval 1200 second, closed_at = closed_at - interval 1500 second").update()
        jdbcClient.sql("update task set status = 'ASKED' where id = ?").param(first.subject.id).update()
        return first to askAgo(first.subject, 600)
    }

    // 한 PR에 900초 전에 물은 질문 둘이 열려 있다.
    private fun askTwo(): Pair<Inquiry, Inquiry> {
        val first: Inquiry = askOnTrackedPullRequest(askedAgo = 900)
        return first to askAgo(first.subject, 900)
    }

    private fun askAgo(subject: InquirySubject, seconds: Long): Inquiry = ask(subject, 30, recommended = 1).also {
        jdbcClient.sql("update reply r join inquiry q on q.asked_at = r.created_at set r.created_at = r.created_at - interval ? second, r.sent_at = r.sent_at - interval ? second, q.asked_at = q.asked_at - interval ? second where q.id = ?")
            .params(seconds, seconds, seconds, it.id.value).update()
    }

    private fun review(text: String, id: Int, at: Instant = Instant.now(), by: IssueAuthor = IssueAuthor("owner", "OWNER", OPERATOR), isWithLine: Boolean = false) {
        val review = SubmittedReview(ReviewState.CHANGES_REQUESTED, "c".repeat(40))
        comments.remarks += Remark("https://github.test/pull/30#pullrequestreview-$id", by, text, at, review = review)
        if (isWithLine) comments.remarks += Remark("https://github.test/pull/30#discussion_r$id", by, "이름이 깁니다", at, RemarkedLine("a.kt", 3, "+val name = 1"), review)
    }

    // 답을 반영해 작업을 끝내고 PR로 돌아온 뒤, PR의 댓글을 다시 읽는다.
    private fun fix(question: Inquiry): String {
        val taskId: TaskId = (question.subject as InquirySubject.OfTask).taskId
        jdbcClient.sql("update task set status = 'PR_OPENED' where id = ?").param(taskId.value).update()
        val now = PullRequestSnapshot(PullRequestState.OPEN, "c".repeat(40), Instant.now().minusSeconds(3600), endedAt = null, updatedAt = Instant.now(), conflicted = false)
        val isStarted: Boolean = reviewFixStarter.start(checkNotNull(taskRepository.find(taskId)), now, CiStatus.PASSED, conflicted = false)
        return "$isStarted ${taskFixRepository.findAll(taskId).map { it.cause.kind }}"
    }

    private fun ask(subject: InquirySubject, number: Int, recommended: Int?, options: List<String> = listOf("이것", "저것")): Inquiry {
        val content: InquiryContent = InquiryContent.of("무엇으로 할까요?", "배경", options, recommended)
        return checkNotNull(transactionTemplate.execute { inquiryDesk.ask(InquiryDraft(subject, project.ref, number, content, grade = MergeGrade.T1)) }).also { keep() }
    }

    private fun keep() {
        sendReplies.execute()
        keepNeedsHumanLabels.execute()
        sendReplies.execute()
    }

    private fun find(question: Inquiry): Inquiry = checkNotNull(inquiryRepository.find(question.id))

    private fun describe(question: Inquiry): String = question.answer?.let { "${it.option} ${it.text}" } ?: question.status.name

    private fun lastComment(): String = comments.written.last()

    companion object {
        private const val OPERATOR = 1L
    }
}
