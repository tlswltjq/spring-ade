package com.ade.application

import com.ade.ProjectAppTest
import com.ade.TestGoals
import com.ade.domain.CiStatus
import com.ade.domain.Goal
import com.ade.domain.GoalAdvancer
import com.ade.domain.GoalStatus
import com.ade.domain.Inquiry
import com.ade.domain.InquiryChoice
import com.ade.domain.InquiryContent
import com.ade.domain.InquiryDesk
import com.ade.domain.InquiryDraft
import com.ade.domain.InquiryStatus
import com.ade.domain.InquirySubject
import com.ade.domain.IssueAuthor
import com.ade.domain.IssueLabel
import com.ade.domain.LabelChange
import com.ade.domain.MergeGrade
import com.ade.domain.OpenIssue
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
import com.ade.storage.GoalRepository
import com.ade.storage.InquiryRepository
import com.ade.storage.TaskFixRepository
import com.ade.storage.TaskRepository
import com.ade.testAgent
import java.time.Instant
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.context.annotation.Import
import org.springframework.transaction.support.TransactionTemplate

// needs-human 라벨로 답하는 흐름의 예외 상황. 답이 끝까지 전해지는지 DB와 이슈의 댓글로 확인한다.
@Import(TestGoals::class)
class AnswerByLabelFlowTest(
    @param:Autowired private val keepNeedsHumanLabels: KeepNeedsHumanLabels,
    @param:Autowired private val sendReplies: SendReplies,
    @param:Autowired private val answerInquiry: AnswerInquiry,
    @param:Autowired private val submitIssueRequests: SubmitIssueRequests,
    @param:Autowired private val registerAgent: RegisterAgent,
    @param:Autowired private val goalAdvancer: GoalAdvancer,
    @param:Autowired private val goalRepository: GoalRepository,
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
        // 가짜 댓글에는 저장소가 없어, 다른 테스트의 프로젝트가 같은 댓글을 읽는다.
        jdbcClient.sql("update project set state = 'PAUSED' where state = 'READY'").update()
        project = createProject(ProjectState.READY)
        issueTracker.writers += listOf(WRITER, "kim")
    }

    @AfterEach
    fun clean() {
        goals.clean()
        listOf("needs_human_label", "issue_request", "issue_watch", "issue_assignment", "issue_triage", "project_issue_flow", "issue_title", "reply", "restored_task", "restoration", "auto_merge", "project_auto_merge", "pull_request", "task_fix", "task_prior", "task", "agent_version", "agent")
            .forEach { jdbcClient.sql("delete from $it").update() }
    }

    // ---- 질문 둘 가운데 하나에만 답한 경우

    @Test
    @DisplayName("질문 둘 가운데 하나에만 답하고 라벨을 떼면, 남은 질문은 추천대로 진행하지 않고 다시 묻는다")
    fun asksRemaining() {
        val (first: Inquiry, second: Inquiry) = askTwoOnPullRequest()
        say(30, "${first.id.label} 2")
        age(30, remove = true)
        repeat(3) { keep() }
        assertEquals("2 저것", describe(find(first)))
        assertTrue(find(second).isOpen, "둘째 질문에 저장된 답: ${describe(find(second))}")
    }

    @Test
    @DisplayName("같은 상황에서 라벨을 다시 붙이는 GitHub 호출이 한 번 실패해도, 남은 질문을 추천대로 진행하지 않는다")
    fun asksRemainingAfterFailedAttach() {
        val (first: Inquiry, second: Inquiry) = askTwoOnPullRequest()
        say(30, "${first.id.label} 2")
        age(30, remove = true)
        // 댓글을 읽은 뒤부터 이 PR의 GitHub 호출이 실패한다. 곧 라벨을 다시 붙이지 못한다.
        comments.onRead = { issueTracker.brokenIssues += 30 }
        keep()
        comments.onRead = {}
        issueTracker.brokenIssues.clear()
        assertEquals("2 저것", describe(find(first)))
        assertTrue("${second.id.label}에는 아직 답변이 없습니다." in lastComment(), lastComment())
        keep()
        assertTrue(find(second).isOpen, "둘째 질문에 저장된 답: ${describe(find(second))}, 댓글: ${comments.written.takeLast(2)}")
    }

    @Test
    @DisplayName("질문 둘 가운데 하나에 '/ade Q12 2'로 답하고 라벨을 떼면, '/ade'를 먼저 처리했어도 남은 질문을 추천대로 진행하지 않는다")
    fun asksRemainingAfterCommand() {
        issueTracker.writers += "owner"
        val first: Inquiry = askTask(1)
        val second: Inquiry = askTask(1)
        say(1, "/ade ${first.id.label} 2", by = IssueAuthor("owner", "OWNER", OPERATOR))
        submitIssueRequests.execute()
        assertEquals("2 저것", describe(find(first)))
        age(1, remove = true, by = "owner", userId = OPERATOR)
        keep()
        assertTrue(find(second).isOpen, "둘째 질문에 저장된 답: ${describe(find(second))}, 댓글: ${lastComment()}")
    }

    @Test
    @DisplayName("위와 같은 댓글을 라벨 쪽에서 먼저 읽으면 남은 질문은 다시 묻는다")
    fun asksRemainingBeforeCommand() {
        val first: Inquiry = askTask(1)
        val second: Inquiry = askTask(1)
        say(1, "/ade ${first.id.label} 2")
        age(1, remove = true)
        keep()
        assertEquals("2 저것", describe(find(first)))
        assertTrue(find(second).isOpen, "둘째 질문에 저장된 답: ${describe(find(second))}, 댓글: ${lastComment()}")
    }

    // GitHub에서 읽은 질문의 댓글. PR인지는 이것으로 안다.
    // ---- GitHub 리뷰로 답한 경우

    @Test
    @DisplayName("PR의 질문에 Request changes로 답하고 라벨을 뗐으면, 그 답으로 작업을 끝낸 뒤 같은 리뷰를 다시 고치지 않는다")
    fun doesNotFixAnswerAgain() {
        val question: Inquiry = answerByReview("2\n버튼 색은 그대로 둡니다.")
        assertEquals("2 저것\n덧붙인 말: 버튼 색은 그대로 둡니다.", describe(find(question)), lastComment())
        assertEquals("false []", fixAfterAnswer(question))
    }

    @Test
    @DisplayName("같은 리뷰에서 줄에도 댓글을 달았으면, 줄에 단 것은 답에 넣지 않았으므로 이어서 고친다")
    fun fixesLineCommentsOfAnswer() {
        val question: Inquiry = answerByReview("2", isWithLine = true)
        assertEquals("2 저것", describe(find(question)), lastComment())
        assertEquals("true [REVIEW]", fixAfterAnswer(question))
    }

    @Test
    @DisplayName("Request changes를 남기고 ADE 화면에서 답했으면, 리뷰는 답이 아니므로 이어서 고친다")
    fun fixesReviewBesideAnswer() {
        val question: Inquiry = askOnTrackedPullRequest()
        review("버튼 색을 파란색으로 바꿔 주세요.")
        answerInquiry.execute(question.id, InquiryChoice.Option(1), viewer)
        assertEquals("true [REVIEW]", fixAfterAnswer(question))
    }

    @Test
    @DisplayName("Request changes 뒤에 댓글로 조건을 덧붙여 답했어도, 리뷰까지 답으로 읽었으므로 다시 고치지 않는다")
    fun doesNotFixEarlierReviewOfAnswer() {
        val question: Inquiry = askOnTrackedPullRequest(askedAgo = 600)
        review("2\n버튼 색은 그대로 둡니다.", at = Instant.now().minusSeconds(300))
        sayOnPullRequest("테스트도 추가해 주세요.")
        issueTracker.unlabel(30, IssueLabel.NEEDS_HUMAN, "owner", userId = OPERATOR)
        keep()
        assertEquals("2 저것\n덧붙인 말: 버튼 색은 그대로 둡니다.\n\n테스트도 추가해 주세요.", describe(find(question)), lastComment())
        assertEquals("false []", fixAfterAnswer(question))
    }

    @Test
    @DisplayName("Request changes를 남기고 질문에는 /ade 명령어로 답했으면, 명령어만 답이므로 리뷰는 이어서 고친다")
    fun fixesReviewBesideCommand() {
        val question: Inquiry = askOnTrackedPullRequest(askedAgo = 600)
        review("버튼 색을 파란색으로 바꿔 주세요.", at = Instant.now().minusSeconds(300))
        sayOnPullRequest("/ade ${question.id.label} 1")
        submitIssueRequests.execute()
        assertEquals("1 이것", describe(find(question)), lastComment())
        assertEquals("true [REVIEW]", fixAfterAnswer(question))
    }

    // PR의 댓글은 이슈의 댓글로도, PR에서 오간 말로도 읽힌다.
    private fun sayOnPullRequest(text: String) {
        say(30, text, IssueAuthor("owner", "OWNER", OPERATOR))
        comments.remarks += comments.posted.last().remark
    }

    private fun answerByReview(text: String, isWithLine: Boolean = false): Inquiry {
        val question: Inquiry = askOnTrackedPullRequest()
        review(text, isWithLine)
        issueTracker.unlabel(30, IssueLabel.NEEDS_HUMAN, "owner", userId = OPERATOR)
        keep()
        return question
    }

    private fun askOnTrackedPullRequest(askedAgo: Long = 0): Inquiry {
        issueTracker.writers += "owner"
        issueTracker.pullRequests[30] = emptySet()
        return askTask(30, isOpened = true).also {
            postQuestionOnPullRequest()
            jdbcClient.sql("update reply r join inquiry q on q.asked_at = r.created_at set r.created_at = r.created_at - interval ? second, r.sent_at = r.sent_at - interval ? second, q.asked_at = q.asked_at - interval ? second").params(askedAgo, askedAgo, askedAgo).update()
            jdbcClient.sql("insert into pull_request (task_id, pr_number, state, person_commits, opened_at) values (?, 30, 'OPEN', 0, utc_timestamp(6) - interval 1 hour)").param((it.subject as InquirySubject.OfTask).taskId.value).update()
            jdbcClient.sql("update task set pr_url = 'https://github.test/pull/30' where id = ?").param((it.subject as InquirySubject.OfTask).taskId.value).update()
        }
    }

    private fun review(text: String, isWithLine: Boolean = false, at: Instant = Instant.now()) {
        val author = IssueAuthor("owner", "OWNER", OPERATOR)
        val review = SubmittedReview(ReviewState.CHANGES_REQUESTED, "c".repeat(40))
        comments.remarks += Remark("https://github.test/pull/30#pullrequestreview-9", author, text, at, review = review)
        if (isWithLine) comments.remarks += Remark("https://github.test/pull/30#discussion_r9", author, "이름이 깁니다", at, RemarkedLine("a.kt", 3, "+val name = 1"), review)
    }

    // 답을 반영해 작업을 끝내고 PR로 돌아온 뒤, PR의 댓글을 다시 읽는다.
    private fun fixAfterAnswer(question: Inquiry): String {
        val taskId: TaskId = (question.subject as InquirySubject.OfTask).taskId
        jdbcClient.sql("update task set status = 'PR_OPENED' where id = ?").param(taskId.value).update()
        val now = PullRequestSnapshot(PullRequestState.OPEN, "c".repeat(40), Instant.now().minusSeconds(3600), endedAt = null, updatedAt = Instant.now(), conflicted = false)
        val isStarted: Boolean = reviewFixStarter.start(checkNotNull(taskRepository.find(taskId)), now, CiStatus.PASSED, conflicted = false)
        return "$isStarted ${taskFixRepository.findAll(taskId).map { it.cause.kind }}"
    }

    // ---- 두 번째 재검증에서 나온 것

    @Test
    @DisplayName("안내대로 답변 전체를 새로 썼을 때, 이미 받은 질문에 적은 번호를 남은 질문의 선택지로 저장하지 않는다")
    fun doesNotReuseNumberOfAnsweredQuestion() {
        val first: Inquiry = askTask(1)
        val second: Inquiry = askTask(1)
        say(1, "${first.id.label} 2\n${second.id.label} 7")
        unlabel(1)
        keep()
        assertEquals("2 저것", describe(find(first)))
        assertTrue(find(second).isOpen && "답변 전체를 댓글로 새로 작성해 주세요" in lastComment(), lastComment())
        say(1, "${first.id.label} 2\n${second.id.label} 제3의 방식으로 새로 만듭니다", at = Instant.now().plusSeconds(2))
        issueTracker.unlabel(1, IssueLabel.NEEDS_HUMAN, WRITER, at = Instant.now().plusSeconds(3))
        keep()
        assertFalse(find(second).answer?.option == 2, "둘째 질문에 저장된 답: ${describe(find(second))}")
    }

    @Test
    @DisplayName("동료가 화면에서 이미 답한 질문에 문장으로 답했으면, 새로 달린 다른 질문의 답으로 저장하지 않는다")
    fun doesNotAnswerOtherQuestion() {
        val first: Inquiry = askTask(1)
        val second: Inquiry = askTask(1)
        answerInquiry.execute(first.id, InquiryChoice.Option(1), viewer)
        keep()
        say(1, "${first.id.label}은 2번으로 해 주세요", at = Instant.now().plusSeconds(2))
        issueTracker.unlabel(1, IssueLabel.NEEDS_HUMAN, WRITER, at = Instant.now().plusSeconds(3))
        keep()
        assertTrue(find(second).isOpen, "둘째 질문에 저장된 답: ${describe(find(second))}")
    }

    @Test
    @DisplayName("거절한 댓글은, 그 뒤에 bot이 라벨을 한 번 떼었어도 다시 읽지 않는다")
    fun remembersRefusedCommentAfterBot() {
        val first: Inquiry = askTask(1)
        val second: Inquiry = askTask(1)
        say(1, "2")
        unlabel(1)
        keep()
        assertTrue(find(first).isOpen && find(second).isOpen)
        issueTracker.changes[1 to IssueLabel.NEEDS_HUMAN] = LabelChange(isAttached = false, "stale[bot]", null, isServer = false, isBot = true, Instant.now().plusSeconds(1))
        issueTracker.open[1] = issueTracker.open.getValue(1).let { OpenIssue(it.number, it.title, it.author, emptySet(), it.assignees, it.createdAt) }
        keep()
        assertTrue("사람이 뗀 라벨만" in lastComment(), lastComment())
        answerInquiry.execute(first.id, InquiryChoice.Option(1), viewer)
        issueTracker.unlabel(1, IssueLabel.NEEDS_HUMAN, WRITER, at = Instant.now().plusSeconds(2))
        keep()
        assertTrue(find(second).isOpen, "둘째 질문에 저장된 답: ${describe(find(second))}, ${lastComment()}")
    }

    @ParameterizedTest
    @DisplayName("서버가 목표를 계속할지 물었을 때 1번을 고른 뒤 흔한 말로 멈추라고 했으면, 목표를 계속하지 않는다")
    @ValueSource(strings = ["1 / 중단이요", "1 / 중단시켜 주세요", "1 / 더 하지 마세요", "1 / 여기까지만 할게요", "1 / 아닙니다. 여기서 끝내 주세요", "1 / 일단 멈춤", "1 / 이제 멈추겠습니다"])
    fun stopsInPlainWordsAfterCarryOn(texts: String) {
        val goal: Goal = askGoalByServer()
        answerGoal(goal, inquiryDesk.findAll(InquirySubject.Goal(goal.id.value)).single(), texts)
    }

    @ParameterizedTest
    @DisplayName("나누는 agent가 물었을 때 흔한 말로 멈추라고 했으면, 목표를 계속하지 않는다")
    @ValueSource(strings = ["중단이요", "중단하는 게 좋겠습니다", "중단시켜 주세요", "중단했으면 합니다", "중단하기로 했습니다", "취소하기로 했습니다", "여기까지만 하고 끝내 주세요", "여기서 끝내 주세요", "더 이상 하지 마세요", "이 목표는 포기하겠습니다"])
    fun stopsInPlainWordsOnAgentQuestion(texts: String) {
        open(100)
        val goal: Goal = goals.create(viewer, project)
        answerGoal(goal, ask(InquirySubject.Goal(goal.id.value), 100, recommended = 1), texts)
    }

    @Test
    @DisplayName("거절된 뒤 앞의 댓글을 고쳐 답하면 받는다")
    fun readsEditAfterRefusal() {
        val question: Inquiry = askTask(1)
        say(1, "7")
        unlabel(1)
        keep()
        assertTrue(find(question).isOpen)
        val first: PostedComment = comments.posted.last { it.remark.text == "7" }
        comments.posted -= first
        comments.posted += PostedComment(1, isPullRequest = false, Remark(first.remark.url, first.remark.author, "2", first.remark.writtenAt), updatedAt = Instant.now().plusSeconds(2))
        issueTracker.unlabel(1, IssueLabel.NEEDS_HUMAN, WRITER, at = Instant.now().plusSeconds(3))
        keep()
        assertEquals("2 저것", describe(find(question)), lastComment())
    }

    @Test
    @DisplayName("거절된 두 질문의 댓글을 고쳐 답하면, 끝난 질문의 답을 섞지 않는다")
    fun readsEditOfSeveral() {
        val first: Inquiry = askTask(1)
        val second: Inquiry = askTask(1)
        say(1, "${first.id.label} 2\n${second.id.label} 7")
        unlabel(1)
        keep()
        val old: PostedComment = comments.posted.last { "7" in it.remark.text }
        comments.posted -= old
        comments.posted += PostedComment(1, isPullRequest = false, Remark(old.remark.url, old.remark.author, "${first.id.label} 2\n${second.id.label} 제3의 방식으로 새로 만듭니다", old.remark.writtenAt), updatedAt = Instant.now().plusSeconds(2))
        issueTracker.unlabel(1, IssueLabel.NEEDS_HUMAN, WRITER, at = Instant.now().plusSeconds(3))
        keep()
        assertEquals("null 제3의 방식으로 새로 만듭니다", describe(find(second)), lastComment())
    }

    @Test
    @DisplayName("이슈를 닫았다 연 뒤에 답해도 받는다. 닫으면서 뗀 것은 답이 아니다")
    fun survivesCloseAndReopen() {
        val question: Inquiry = askTask(1)
        say(1, "2")
        unlabel(1)
        val closed: OpenIssue = checkNotNull(issueTracker.open.remove(1))
        keep()
        assertTrue(find(question).isOpen)
        issueTracker.add(closed)
        jdbcClient.sql("update needs_human_label set closed_at = closed_at - interval 6 minute").update()
        issueTracker.changes[1 to IssueLabel.NEEDS_HUMAN] = with(issueTracker.changes.getValue(1 to IssueLabel.NEEDS_HUMAN)) { LabelChange(isAttached, login, userId, isServer, isBot, Instant.now().minusSeconds(600)) }
        keep()
        assertTrue(find(question).isOpen, describe(find(question)))
        say(1, "1", at = Instant.now().plusSeconds(1))
        issueTracker.unlabel(1, IssueLabel.NEEDS_HUMAN, WRITER, at = Instant.now().plusSeconds(2))
        keep()
        assertEquals("1 이것", describe(find(question)), lastComment())
    }

    private fun postQuestionOnPullRequest() {
        val at: Instant = Instant.now().minusSeconds(600)
        comments.posted += PostedComment(30, isPullRequest = true, Remark("https://github.test/pull/30#issuecomment-q", IssueAuthor("ade[bot]", "NONE"), comments.written.first(), at), at)
    }

    private fun askTwoOnPullRequest(): Pair<Inquiry, Inquiry> {
        issueTracker.pullRequests[30] = emptySet()
        val first: Inquiry = askTask(30, isOpened = true)
        postQuestionOnPullRequest()
        return first to askTask(30, isOpened = true)
    }

    // ---- 답으로 읽을 수 없는 글을 버리고 추천을 따르는 경우

    @ParameterizedTest
    @DisplayName("질문의 번호만 쓰고 답을 빠뜨렸으면, 댓글이 없었다며 추천대로 진행하지 않는다")
    @ValueSource(strings = ["", ".", ":"])
    fun asksAgainForBareLabel(ending: String) {
        val question: Inquiry = askTask(1)
        say(1, "${question.id.label}$ending")
        age(1, remove = true)
        keep()
        assertTrue(find(question).isOpen, "저장된 답: ${describe(find(question))}, 댓글: ${lastComment()}")
    }

    @Test
    @DisplayName("쓰기 권한자가 '/ade'로 시작하는 댓글에 조건을 쓰고 다른 댓글에 번호를 썼으면, 조건을 알리지 않고 버리지 않는다")
    fun keepsConditionInCommand() {
        val question: Inquiry = askTask(1)
        val before: Int = comments.written.size
        say(1, "/ade 결제 화면은 건드리지 마세요")
        say(1, "1")
        unlabel(1)
        submitIssueRequests.execute()
        keep()
        val told: List<String> = comments.written.drop(before)
        assertTrue(find(question).isOpen || "결제 화면" in checkNotNull(find(question).answer).text || told.any { "/ade" in it }, "저장된 답: ${describe(find(question))}, 댓글: $told")
    }

    @Test
    @DisplayName("PR의 질문에 review로 답하고 라벨을 떼면 그 답을 받는다. 질문의 댓글이 라벨을 떼기 전에 달려 있을 때다")
    fun readsReview() {
        issueTracker.pullRequests[30] = emptySet()
        val question: Inquiry = askTask(30, isOpened = true)
        postQuestionOnPullRequest()
        comments.remarks += Remark("https://github.test/pull/30#pullrequestreview-1", IssueAuthor(WRITER, "COLLABORATOR"), "2", Instant.now())
        age(30, remove = true)
        keep()
        assertEquals("2 저것", describe(find(question)), lastComment())
    }

    // ---- 목표를 멈추라는 말

    @ParameterizedTest
    @DisplayName("서버가 목표를 계속할지 물었을 때 1번을 고른 뒤 멈추라고 했으면, 목표를 계속하지 않는다")
    @ValueSource(strings = ["1 / 멈춰 주세요. 비용이 너무 큽니다.", "1 / 아니요, 중단해 주세요", "1^멈춰 주세요", "1 / 2로 할게요", "1 / 계속하지 마세요"])
    fun stopsAfterCarryOn(texts: String) {
        val goal: Goal = askGoalByServer()
        val question: Inquiry = inquiryDesk.findAll(InquirySubject.Goal(goal.id.value)).single()
        answerGoal(goal, question, texts)
    }

    @ParameterizedTest
    @DisplayName("나누는 agent가 물었을 때, 멈추라는 말에 다른 말을 덧붙여도 목표를 계속하지 않는다")
    @ValueSource(strings = ["중단", "중단 / 고맙습니다", "중단 / 비용이 너무 큽니다", "중단^비용이 너무 큽니다", "멈춰 주세요", "1 / 멈춰 주세요", "1^중단"])
    fun stopsOnAgentQuestion(texts: String) {
        open(100)
        val goal: Goal = goals.create(viewer, project)
        val question: Inquiry = ask(InquirySubject.Goal(goal.id.value), 100, recommended = 1)
        answerGoal(goal, question, texts)
    }

    private fun askGoalByServer(): Goal {
        open(100)
        val goal: Goal = goals.create(viewer, project, round = 5)
        goalAdvancer.advance(goal.id)
        keep()
        return goal
    }

    // 다시 묻거나 멈춰야 한다. 계속하면 안 된다.
    private fun answerGoal(goal: Goal, question: Inquiry, texts: String) {
        texts.split(" / ").forEach { say(100, it.replace('^', '\n'), by = IssueAuthor("owner", "OWNER", OPERATOR)) }
        issueTracker.unlabel(100, IssueLabel.NEEDS_HUMAN, "owner", userId = OPERATOR)
        keep()
        goalAdvancer.advance(goal.id)
        val status: GoalStatus = checkNotNull(goalRepository.find(goal.id)).status
        assertTrue(find(question).isOpen || status.isEnded, "목표의 상태: $status, 회차 상한: ${goalRepository.find(goal.id)?.limits?.rounds}, 저장된 답: ${describe(find(question))}")
    }

    // ---- 다른 사람

    @Test
    @DisplayName("라벨을 다시 붙이기 전에 쓴 답은 버린다고 알리고, 새로 쓴 답을 받는다")
    fun tellsUnreadAnswerOfOperator() {
        open(100)
        val goal: Goal = goals.create(viewer, project)
        val ofGoal: Inquiry = ask(InquirySubject.Goal(goal.id.value), 100, recommended = 1)
        val ofTask: Inquiry = askTask(100)
        // 운영자는 목표의 질문에 답했다. 아직 라벨을 떼지 않았다.
        say(100, "${ofGoal.id.label} 2", by = IssueAuthor("owner", "OWNER", OPERATOR))
        // 쓰기 권한자가 자기 질문에 없는 번호로 답하고 라벨을 뗐다. 목표의 질문에는 답할 수 없는 사람이다.
        say(100, "${ofTask.id.label} 7")
        unlabel(100)
        keep()
        assertTrue(find(ofGoal).isOpen && find(ofTask).isOpen)
        // 운영자가 라벨을 뗀다. 운영자의 답은 한 번도 읽지 않은 것이다.
        issueTracker.writers += "owner"
        issueTracker.unlabel(100, IssueLabel.NEEDS_HUMAN, "owner", userId = OPERATOR)
        keep()
        assertTrue(find(ofGoal).isOpen && "라벨을 다시 붙이기 전에 쓴 댓글은 다시 읽지 않으므로" in lastComment(), lastComment())
        say(100, "${ofGoal.id.label} 2", by = IssueAuthor("owner", "OWNER", OPERATOR))
        say(100, "${ofTask.id.label} 1", by = IssueAuthor("owner", "OWNER", OPERATOR))
        issueTracker.unlabel(100, IssueLabel.NEEDS_HUMAN, "owner", userId = OPERATOR)
        keep()
        assertEquals("2 저것", describe(find(ofGoal)), lastComment())
    }

    @Test
    @DisplayName("먼저 쓴 댓글을 나중에 고쳐 번호를 바꿨으면, 그사이 쓴 댓글의 번호를 답으로 저장하지 않는다")
    fun followsLastEdit() {
        val question: Inquiry = askTask(1)
        say(1, "1")
        say(1, "2")
        val first: PostedComment = comments.posted.first { it.remark.text == "1" }
        comments.posted -= first
        comments.posted += PostedComment(1, isPullRequest = false, Remark(first.remark.url, first.remark.author, "최종 답변은 1번입니다", first.remark.writtenAt), updatedAt = Instant.now().plusSeconds(5))
        unlabel(1)
        keep()
        assertFalse(find(question).answer?.option == 2, "저장된 답: ${describe(find(question))}")
    }

    // ---- 한 댓글에 여러 질문

    @Test
    @DisplayName("한 댓글에 두 질문의 답을 적었는데 하나를 화면에서 먼저 답했으면, 끝난 질문의 답을 남은 질문의 답에 붙이지 않는다")
    fun doesNotMixClosedAnswer() {
        val first: Inquiry = askTask(1)
        val second: Inquiry = askTask(1)
        say(1, "${first.id.label} 2\n${second.id.label} 1")
        answerInquiry.execute(first.id, InquiryChoice.Option(2), viewer)
        unlabel(1)
        keep()
        assertEquals("1 이것", describe(find(second)), lastComment())
    }

    @Test
    @DisplayName("한 댓글에 두 질문의 답을 적었는데 둘째 줄을 들여쓰거나 목록으로 적었으면, 둘째 답을 첫 질문의 조건으로 저장하지 않는다")
    fun doesNotSwallowIndentedAnswer() {
        val first: Inquiry = askTask(1)
        val second: Inquiry = askTask(1)
        say(1, "${first.id.label} 2\n - ${second.id.label} 1")
        unlabel(1)
        keep()
        assertFalse(second.id.label in find(first).answer?.text.orEmpty(), "첫 질문에 저장된 답: ${describe(find(first))}, 둘째: ${describe(find(second))}, 댓글: ${lastComment()}")
    }

    // ---- 그 밖

    @Test
    @DisplayName("기다리는 동안 GitHub를 1분에 한 번만 부른다")
    fun callsOnceAMinute() {
        (1..10).forEach { askTask(it) }
        issueTracker.calls.clear()
        repeat(10) { keepNeedsHumanLabels.execute() }
        assertTrue(issueTracker.calls.size <= 10, "${issueTracker.calls.groupingBy { it.substringBefore(' ') }.eachCount()}")
    }

    @Test
    @DisplayName("더는 붙이지 않기로 한 뒤에는 1분마다 이슈마다 GitHub를 부르지 않는다")
    fun callsOnceAMinuteAfterDismissal() {
        (1..5).forEach { number ->
            askTask(number)
            repeat(4) {
                issueTracker.unlabel(number, IssueLabel.NEEDS_HUMAN, "triager", at = Instant.now().plusSeconds(it.toLong()))
                keep()
            }
        }
        assertTrue("더는 다시 붙이지 않습니다" in lastComment(), lastComment())
        issueTracker.calls.clear()
        repeat(10) { keepNeedsHumanLabels.execute() }
        assertTrue(issueTracker.calls.size <= 10, "${issueTracker.calls.groupingBy { it.substringBefore(' ') }.eachCount()}")
    }

    @Test
    @DisplayName("거절을 알린 뒤 라벨을 붙이지 못했어도 같은 안내를 두 번 달지 않고, 다시 붙인 뒤 새 댓글을 받는다")
    fun survivesFailedAttachAfterRefusal() {
        issueTracker.pullRequests[30] = emptySet()
        val question: Inquiry = askTask(30, isOpened = true)
        postQuestionOnPullRequest()
        say(30, "7")
        unlabel(30)
        comments.onRead = { issueTracker.brokenIssues += 30 }
        keep()
        comments.onRead = {}
        issueTracker.brokenIssues.clear()
        repeat(2) { keep() }
        assertEquals(2, comments.written.size, comments.written.toString())
        assertEquals(setOf(IssueLabel.NEEDS_HUMAN), issueTracker.pullRequests[30])
        say(30, "2")
        unlabel(30)
        keep()
        assertEquals("2 저것", describe(find(question)))
    }

    // 작업 하나가 이슈에 묻고 라벨까지 붙인다.
    private fun askTask(number: Int, isOpened: Boolean = false): Inquiry {
        if (!isOpened && number !in issueTracker.open) open(number)
        return ask(InquirySubject.OfTask(insertTask()), number, recommended = 1)
    }

    // 한 이슈의 작업을 범위로 나눠 맡긴 것. 질문의 이슈 번호는 따로 정하므로 작업의 번호는 겹치지 않게만 한다.
    private fun insertTask(): TaskId = TaskId(testProjects.insertTask(project, "ASKED", issue = ++inserted))

    private fun ask(subject: InquirySubject, number: Int, recommended: Int?): Inquiry {
        val content: InquiryContent = InquiryContent.of("무엇으로 할까요?", "배경", listOf("이것", "저것"), recommended)
        return checkNotNull(transactionTemplate.execute { inquiryDesk.ask(InquiryDraft(subject, project.ref, number, content, grade = MergeGrade.T1)) }).also { keep() }
    }

    private fun open(number: Int) = issueTracker.add(OpenIssue(number, "이슈 $number", IssueAuthor("octo", "OWNER"), emptySet(), assignees = emptyList(), Instant.now()))

    private fun say(number: Int, text: String, by: IssueAuthor = IssueAuthor(WRITER, "COLLABORATOR"), at: Instant = Instant.now()) {
        written++
        comments.posted += PostedComment(number, isPullRequest = number in issueTracker.pullRequests, Remark("https://github.test/issues/$number#issuecomment-$written", by, text, at), at)
    }

    private fun unlabel(number: Int) = issueTracker.unlabel(number, IssueLabel.NEEDS_HUMAN, WRITER)

    // 라벨을 뗀 지 2분이 지났다. 물은 것은 그보다 앞이다.
    private fun age(number: Int, remove: Boolean = false, by: String = WRITER, userId: Long? = null) {
        if (remove) issueTracker.unlabel(number, IssueLabel.NEEDS_HUMAN, by, userId = userId)
        jdbcClient.sql("update reply set sent_at = sent_at - interval 10 minute").update()
        val change: LabelChange = issueTracker.changes.getValue(number to IssueLabel.NEEDS_HUMAN)
        issueTracker.changes[number to IssueLabel.NEEDS_HUMAN] = with(change) { LabelChange(isAttached, login, this.userId, isServer, isBot, Instant.now().minusSeconds(150)) }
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
        private const val WRITER = "octocat"
        private const val OPERATOR = 1L
    }
}
