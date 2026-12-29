package com.ade.application

import com.ade.FakeIssueClassifier
import com.ade.FakeIssueReader
import com.ade.ProjectAppTest
import com.ade.TestGoals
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
import com.ade.domain.IssueFlowMode
import com.ade.domain.IssueLabel
import com.ade.domain.LabelChange
import com.ade.domain.OpenIssue
import com.ade.domain.PostedComment
import com.ade.domain.Project
import com.ade.domain.ProjectState
import com.ade.domain.Remark
import com.ade.domain.TaskId
import com.ade.storage.GoalRepository
import com.ade.storage.InquiryRepository
import com.ade.testAgent
import java.time.Instant
import java.time.temporal.ChronoUnit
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

// needs-human 라벨로 답할 때의 예외 상황. 받은 답은 바꿀 수 없으므로, 뜻이 분명하지 않은 것을 답으로 저장하지 않는지 본다.
@Import(TestGoals::class)
class AnswerByLabelTest(
    @param:Autowired private val keepNeedsHumanLabels: KeepNeedsHumanLabels,
    @param:Autowired private val collectNewIssues: CollectNewIssues,
    @param:Autowired private val triageNextIssue: TriageNextIssue,
    @param:Autowired private val startAssignedIssues: StartAssignedIssues,
    @param:Autowired private val sendReplies: SendReplies,
    @param:Autowired private val answerInquiry: AnswerInquiry,
    @param:Autowired private val chooseIssueFlow: ChooseIssueFlow,
    @param:Autowired private val registerAgent: RegisterAgent,
    @param:Autowired private val goalAdvancer: GoalAdvancer,
    @param:Autowired private val goalRepository: GoalRepository,
    @param:Autowired private val classifier: FakeIssueClassifier,
    @param:Autowired private val issueReader: FakeIssueReader,
    @param:Autowired private val inquiryDesk: InquiryDesk,
    @param:Autowired private val inquiryRepository: InquiryRepository,
    @param:Autowired private val transactionTemplate: TransactionTemplate,
    @param:Autowired private val goals: TestGoals,
) : ProjectAppTest() {
    private lateinit var project: Project
    private var written = 0
    private var inserted = 0

    @BeforeEach
    fun turnOn() {
        clean()
        registerAgent.execute(testAgent())
        project = createProject(ProjectState.READY)
        issueTracker.writers += listOf(WRITER, "kim")
    }

    @AfterEach
    fun clean() {
        goals.clean()
        listOf("needs_human_label", "issue_assignment", "issue_triage", "project_issue_flow", "issue_title", "reply", "restored_task", "restoration", "auto_merge", "project_auto_merge", "pull_request", "task_prior", "task", "agent_version", "agent")
            .forEach { jdbcClient.sql("delete from $it").update() }
        classifier.reset()
        issueReader.issue = null
    }

    // ---- 원래 뜻과 다른 답이 저장되는 경우

    @Test
    @DisplayName("동료가 번호를 쓴 뒤 라벨을 뗀 사람이 문장으로 정했으면, 동료의 번호가 답이 되지 않는다")
    fun followsRemoverOverColleague() {
        val question: Inquiry = askTask(1)
        say(1, "2", by = IssueAuthor("kim", "COLLABORATOR"))
        say(1, "2번은 안 됩니다. 1번으로 진행하겠습니다.")
        unlabel(1)
        keep()
        val answered: Inquiry = find(question)
        assertTrue(answered.answer == null || "1번으로 진행하겠습니다" in checkNotNull(answered.answer).text, "저장된 답: ${describe(answered)}")
    }

    @Test
    @DisplayName("번호를 쓴 사람이 문장으로 마음을 바꿨으면 앞의 번호를 고른 것으로 저장하지 않는다")
    fun followsChangeOfMind() {
        val question: Inquiry = askTask(1)
        say(1, "2")
        say(1, "다시 보니 2번은 안 되겠습니다. 1번으로 해 주세요.")
        unlabel(1)
        keep()
        assertFalse(find(question).answer?.option == 2, "저장된 답: ${describe(find(question))}")
    }

    @Test
    @DisplayName("분류 질문에 '2번으로 진행해 주세요'라고 답하면, 다시 분류하는 모델이 2번이 무엇인지 알 수 있다")
    fun passesOptionsToClassifier() {
        chooseIssueFlow.execute(viewer, project.id, IssueFlowMode.TRIAGE)
        hold(1)
        say(1, "2번으로 진행해 주세요")
        classifier.reset()
        unlabel(1)
        repeat(2) { pass() }
        val prompt: String = classifier.jobs.single().prompt
        assertTrue("답: 모든 화면을 고칩니다." in prompt, prompt.substringAfter("# 담당자가 정한 것").take(700))
    }

    @Test
    @DisplayName("쓰기 권한이 있지만 author_association이 CONTRIBUTOR로 오는 사람의 댓글을 버리고 추천대로 진행하지 않는다")
    fun readsWriterWithOtherAssociation() {
        val question: Inquiry = askTask(1)
        say(1, "2", by = IssueAuthor(WRITER, "CONTRIBUTOR"))
        age(1, remove = true)
        keep()
        assertFalse(find(question).answer?.option == 1, "저장된 답: ${describe(find(question))}, 댓글: ${lastComment()}")
    }

    @Test
    @DisplayName("목표의 상한 질문에 운영자가 '2번으로 해 주세요'(2번은 여기서 멈춘다)라고 답하면 목표를 멈춘다")
    fun stopsGoalByNumberInSentence() = assertStopsGoal("2번으로 해 주세요")

    @Test
    @DisplayName("목표의 상한 질문에 운영자가 '중지해 주세요'라고 답하면 목표를 멈춘다")
    fun stopsGoalBySentence() = assertStopsGoal("중지해 주세요")

    @Test
    @DisplayName("목표의 상한 질문에 운영자가 앞에 다른 댓글을 쓰고 '중단'이라고 답하면 목표를 멈춘다")
    fun stopsGoalAfterChatter() = assertStopsGoal("비용을 확인하는 중입니다.", "중단")

    @Test
    @DisplayName("목표의 상한 질문에 운영자가 '2.'이라고 답하면 목표를 멈춘다")
    fun stopsGoalByNumberWithDot() = assertStopsGoal("2.")

    @Test
    @DisplayName("비교: 번호 2만 쓰면 목표를 멈춘다")
    fun stopsGoalByNumber() = assertStopsGoal("2")

    private fun assertStopsGoal(vararg texts: String) {
        open(100)
        val goal: Goal = goals.create(viewer, project, round = 5)
        goalAdvancer.advance(goal.id)
        val question: Inquiry = inquiryDesk.findAll(InquirySubject.Goal(goal.id.value)).single()
        assertEquals("여기서 멈춘다", question.content.options[1])
        keep()
        assertTrue(issueTracker.open.getValue(100).has(IssueLabel.NEEDS_HUMAN))
        texts.forEach { say(100, it, by = IssueAuthor("owner", "OWNER", OPERATOR)) }
        issueTracker.unlabel(100, IssueLabel.NEEDS_HUMAN, "owner", userId = OPERATOR)
        keep()
        assertEquals(InquiryStatus.ANSWERED, find(question).status, lastComment())
        repeat(3) { goalAdvancer.advance(goal.id) }
        val status: GoalStatus = checkNotNull(goalRepository.find(goal.id)).status
        assertTrue(status.isEnded, "목표의 상태: $status, 회차 상한: ${goalRepository.find(goal.id)?.limits?.rounds}, 저장된 답: ${describe(find(question))}")
    }

    @Test
    @DisplayName("한 댓글에 두 질문의 답을 줄마다 적으면 각각의 답으로 읽는다")
    fun readsTwoAnswersInOneComment() {
        val first: Inquiry = askTask(1)
        val second: Inquiry = askTask(1)
        say(1, "${first.id.label} 1\n${second.id.label} 2")
        unlabel(1)
        keep()
        // 나눠 읽지 못하면 받지 않고 다시 물어야 한다. 두 번째 질문의 답까지 첫 질문의 답으로 저장하면 되돌릴 수 없다.
        assertFalse(second.id.label in find(first).answer?.text.orEmpty(), "첫 질문에 저장된 답: ${describe(find(first))}, 둘째: ${describe(find(second))}, 댓글: ${lastComment()}")
    }

    @Test
    @DisplayName("답을 댓글 두 개로 나눠 썼고 합쳐서 길면, 앞의 것을 알리지 않고 버리지 않는다")
    fun doesNotDropSilently() {
        val question: Inquiry = askTask(1)
        say(1, "결제 화면은 절대로 건드리지 않습니다. " + "가".repeat(1500))
        say(1, "나머지는 이렇게 합니다. " + "나".repeat(800))
        unlabel(1)
        keep()
        val stored: String = find(question).answer?.text.orEmpty()
        assertTrue(stored.isEmpty() || "결제 화면은 절대로" in stored || "반영하지" in lastComment(), "저장된 답: ${stored.take(60)}…, 댓글: ${lastComment().take(120)}")
    }

    @Test
    @DisplayName("쓰기 권한자가 '/ade 모든 화면을 고쳐 주세요'라고 쓰고 라벨을 떼면, 댓글이 없었다며 추천대로 진행하지 않는다")
    fun doesNotIgnoreSlashComment() {
        val question: Inquiry = askTask(1)
        say(1, "/ade 저것으로 해 주세요")
        age(1, remove = true)
        keep()
        assertFalse(find(question).answer?.option == 1, "저장된 답: ${describe(find(question))}, 댓글: ${lastComment()}")
    }

    @Test
    @DisplayName("이메일로 답해 뒤에 붙은 인용에 ADE의 표시가 있어도, 사람이 쓴 답을 버리고 추천대로 진행하지 않는다")
    fun readsMailWithMark() {
        val question: Inquiry = askTask(1)
        val asked: String = jdbcClient.sql("select id from reply limit 1").query(String::class.java).single()
        say(1, "2\n\nOn Sat, Dec 27, 2026 at 5:00 PM ade[bot] <notifications@github.com> wrote:\n\n> <!-- ade:$asked -->\n> **Q1. 답변이 필요합니다.**")
        age(1, remove = true)
        keep()
        assertFalse(find(question).answer?.option == 1, "저장된 답: ${describe(find(question))}, 댓글: ${lastComment()}")
    }

    @Test
    @DisplayName("질문의 댓글은 추천이 없다고 안내했는데, 그 뒤 추천이 생겼다고 라벨만 뗀 것을 추천대로 처리하지 않는다")
    fun keepsPromiseOfComment() {
        open(100)
        val goal: Goal = goals.create(viewer, project)
        val question: Inquiry = ask(InquirySubject.Goal(goal.id.value), 100, recommended = null)
        assertTrue("댓글 없이 라벨만 떼면 라벨을 다시 붙입니다." in lastComment(), lastComment())
        // GoalAdvancer가 자동 병합이 다시 켜졌을 때 하는 것과 같다. GitHub에 단 댓글은 고치지 않는다.
        inquiryDesk.refresh(question, InquiryContent.of("무엇으로 할까요?", "배경", listOf("이것", "저것"), recommended = 1))
        age(100, remove = true, by = "owner", userId = OPERATOR)
        keep()
        assertTrue(find(question).isOpen, "저장된 답: ${describe(find(question))}, 댓글: ${lastComment()}")
    }

    @Test
    @DisplayName("작업의 질문이 있는 이슈를 닫으며 라벨을 뗐다가 다시 열면, 닫을 때 뗀 라벨을 답으로 읽지 않는다")
    fun ignoresRemovalAtClosing() {
        val question: Inquiry = askTask(1)
        val issue: OpenIssue = issueTracker.open.getValue(1)
        age(1, remove = true)
        val closed: OpenIssue = checkNotNull(issueTracker.open.remove(1))
        repeat(2) { keep() }
        assertTrue(find(question).isOpen)
        issueTracker.add(closed)
        keep()
        assertTrue(find(question).isOpen, "저장된 답: ${describe(find(question))}, 댓글: ${lastComment()} ${issue.number}")
    }

    @Test
    @DisplayName("질문이 달린 것과 같은 초에, 질문보다 먼저 쓴 댓글은 답이 아니다")
    fun ignoresCommentJustBefore() {
        val second: Instant = Instant.now().truncatedTo(ChronoUnit.SECONDS).minusSeconds(200)
        open(1)
        say(1, "이 이슈는 급합니다", at = second)
        val question: Inquiry = askTask(1, isOpened = true)
        // GitHub에서 읽은 질문의 댓글. 사람의 댓글 바로 뒤에 달렸다.
        comments.posted += PostedComment(1, isPullRequest = false, Remark("https://github.test/issues/1#issuecomment-q", IssueAuthor("ade[bot]", "NONE"), comments.written.first(), second), second)
        issueTracker.unlabel(1, IssueLabel.NEEDS_HUMAN, WRITER, at = Instant.now().minusSeconds(150))
        keep()
        assertFalse(find(question).answer?.text == "이 이슈는 급합니다", "저장된 답: ${describe(find(question))}")
    }

    // ---- 안내대로 했는데 처리되지 않는 경우

    @Test
    @DisplayName("없는 질문의 번호를 적어 거절됐어도, 그 뒤에 번호만 써서 답하면 받는다")
    fun recoversFromWrongLabel() {
        val question: Inquiry = askTask(1)
        say(1, "Q99999 2")
        unlabel(1)
        keep()
        assertTrue("번호의 질문이 여기에 없거나 이미 끝났습니다" in lastComment(), lastComment())
        say(1, "2")
        unlabel(1)
        keep()
        assertEquals("2 저것", describe(find(question)), lastComment())
    }

    @Test
    @DisplayName("앞서 답한 질문의 번호로 시작하는 문장도 열린 질문이 하나면 답으로 읽는다")
    fun readsMentionOfFormerQuestion() {
        val first: Inquiry = askTask(1)
        answerInquiry.execute(first.id, InquiryChoice.Option(1), viewer)
        keep()
        val second: Inquiry = askTask(1, isOpened = true)
        say(1, "${first.id.label}에서 답한 것과 같은 방식으로 해 주세요")
        unlabel(1)
        keep()
        assertEquals(InquiryStatus.ANSWERED, find(second).status, lastComment())
    }

    @Test
    @DisplayName("질문 둘 가운데 하나에 답해 다시 붙인 뒤, 남은 하나에 번호만 써서 답하면 받는다")
    fun answersRemainingQuestion() {
        val first: Inquiry = askTask(1)
        val second: Inquiry = askTask(1)
        say(1, "${first.id.label} 2")
        unlabel(1)
        keep()
        assertEquals("2 저것", describe(find(first)))
        assertTrue("${second.id.label}에는 아직 답변이 없습니다." in lastComment(), lastComment())
        say(1, "1")
        unlabel(1)
        keep()
        assertEquals("1 이것", describe(find(second)), lastComment())
    }

    @Test
    @DisplayName("번호와 긴 조건을 써서 거절된 뒤, 안내대로 줄인 댓글을 새로 쓰면 받는다")
    fun recoversFromLongAddition() {
        val question: Inquiry = askTask(1)
        say(1, "2")
        say(1, "가".repeat(2000))
        unlabel(1)
        keep()
        assertTrue("내용을 줄여 주세요." in lastComment(), lastComment())
        say(1, "2")
        say(1, "짧은 조건")
        unlabel(1)
        keep()
        assertEquals(InquiryStatus.ANSWERED, find(question).status, lastComment())
    }

    @Test
    @DisplayName("GitHub의 'Quote reply'로 질문을 인용하고 번호를 쓰면 그 선택지를 고른 것이다")
    fun readsQuoteReply() {
        val question: Inquiry = askTask(1)
        say(1, "> **${question.id.label}. 답변이 필요합니다.** 답변을 받을 때까지 이 작업은 대기합니다.\n> 1. 이것 (추천)\n> 2. 저것\n\n2")
        unlabel(1)
        keep()
        assertEquals(2, find(question).answer?.option, "저장된 답: ${describe(find(question))}, 댓글: ${lastComment()}")
    }

    @Test
    @DisplayName("PR의 질문에 review로 답하고 라벨을 떼면, 댓글이 없었다며 추천대로 진행하지 않는다")
    fun readsReviewOnPullRequest() {
        issueTracker.pullRequests[30] = emptySet()
        val question: Inquiry = askTask(30, isOpened = true)
        comments.posted += PostedComment(30, isPullRequest = true, Remark("https://github.test/pull/30#issuecomment-q", IssueAuthor("ade[bot]", "NONE"), comments.written.first(), Instant.now()), Instant.now())
        // review는 이슈의 댓글 목록에 나오지 않는다(HttpIssueComments.findOn). PullRequestComments.findAll에만 있다.
        comments.remarks += Remark("https://github.test/pull/30#pullrequestreview-1", IssueAuthor(WRITER, "COLLABORATOR"), "2", Instant.now())
        age(30, remove = true)
        keep()
        assertFalse(find(question).answer?.option == 1, "저장된 답: ${describe(find(question))}, 댓글: ${lastComment()}")
    }

    @Test
    @DisplayName("질문보다 먼저 쓴 댓글을 고쳐 답했으면, 댓글이 없었다며 추천대로 진행하지 않는다")
    fun readsEditedComment() {
        open(1)
        val at: Instant = Instant.now().minusSeconds(3600)
        val question: Inquiry = askTask(1)
        val edited = Remark("https://github.test/issues/1#issuecomment-9", IssueAuthor(WRITER, "COLLABORATOR"), "${question.id.label} 2", at)
        comments.posted += PostedComment(1, isPullRequest = false, edited, updatedAt = Instant.now())
        age(1, remove = true)
        keep()
        assertFalse(find(question).answer?.option == 1, "저장된 답: ${describe(find(question))}, 댓글: ${lastComment()}")
    }

    @Test
    @DisplayName("라벨을 뗀 것과 같은 초에 달린 새 질문은 그 라벨로 답하지 않는다")
    fun separatesQuestionInSameSecond() {
        val second: Instant = Instant.now().truncatedTo(ChronoUnit.SECONDS).minusSeconds(150)
        val first: Inquiry = askTask(1)
        jdbcClient.sql("update reply set sent_at = sent_at - interval 10 minute").update()
        issueTracker.unlabel(1, IssueLabel.NEEDS_HUMAN, WRITER, at = second)
        val draft = InquiryDraft(InquirySubject.OfTask(insertTask()), project.ref, 1, InquiryContent.of("무엇으로 할까요?", "배경", listOf("이것", "저것"), 1))
        val next: Inquiry = checkNotNull(transactionTemplate.execute { inquiryDesk.ask(draft) })
        sendReplies.execute()
        // 라벨을 뗀 뒤 0.5초 만에 새 질문이 달렸다. GitHub는 초까지만 알려 준다.
        comments.posted += PostedComment(1, isPullRequest = false, Remark("https://github.test/issues/1#issuecomment-q", IssueAuthor("ade[bot]", "NONE"), comments.written.last(), second), second)
        keep()
        assertEquals("1 이것", describe(find(first)))
        assertTrue(find(next).isOpen, "저장된 답: ${describe(find(next))}")
    }

    // ---- 라벨

    @Test
    @DisplayName("사람이 먼저 붙여 둔 needs-human은 질문에 답한 뒤에도 떼지 않는다")
    fun keepsLabelByPerson() {
        issueTracker.add(OpenIssue(1, "이슈 1", IssueAuthor("octo", "OWNER"), setOf("needs-human"), assignees = emptyList(), Instant.now()))
        issueTracker.changes[1 to IssueLabel.NEEDS_HUMAN] = LabelChange(isAttached = true, WRITER, userId = null, isServer = false, isBot = false, Instant.now().minusSeconds(600))
        val question: Inquiry = askTask(1, isOpened = true)
        answerInquiry.execute(question.id, InquiryChoice.Option(1), viewer)
        keep()
        assertEquals(setOf("needs-human"), issueTracker.open.getValue(1).labels)
    }

    @Test
    @DisplayName("라벨을 붙이고 저장하기 전에 서버가 멈춘 사이 사람이 답하고 라벨을 떼면, 다시 켰을 때 답으로 받는다")
    fun answersAfterCrash() {
        val question: Inquiry = askTask(1)
        jdbcClient.sql("delete from needs_human_label").update()
        say(1, "2")
        unlabel(1)
        keep()
        assertEquals("2 저것", describe(find(question)), "라벨: ${issueTracker.open.getValue(1).labels}, 댓글 수: ${comments.written.size}")
    }

    @Test
    @DisplayName("저장소에서 라벨을 지워 이벤트 없이 라벨이 사라지면 다시 붙인다")
    fun attachesAgainWhenLabelVanished() {
        askTask(1)
        val issue: OpenIssue = issueTracker.open.getValue(1)
        issueTracker.add(OpenIssue(1, issue.title, issue.author, emptySet(), emptyList(), issue.createdAt))
        issueTracker.calls.clear()
        repeat(5) { keep() }
        assertEquals(setOf("needs-human"), issueTracker.open.getValue(1).labels, "호출: ${issueTracker.calls}")
    }

    @Test
    @DisplayName("사람이 뗀 HELD PR의 라벨은, 같은 commit에서 질문을 묻고 답한 뒤에도 다시 붙이지 않는다")
    fun keepsHeldDismissed() {
        issueTracker.pullRequests[30] = emptySet()
        val task: String = testProjects.insertTask(project, "PR_OPENED")
        jdbcClient.sql("insert into project_auto_merge (project_id, enabled, reviewer, merge_method, max_files, max_lines, protected_paths, version, updated_at) values (?, true, 'claude-sonnet', 'MERGE', 10, 100, '', 1, now(6))").param(project.id.value).update()
        jdbcClient.sql("insert into pull_request (task_id, pr_number, state, person_commits, opened_at) values (?, 30, 'OPEN', 0, now(6))").param(task).update()
        jdbcClient.sql("insert into auto_merge (task_id, status, head_commit, head_since, policy_version, updated_at) values (?, 'HELD', 'c1', now(6), 1, now(6))").param(task).update()
        keep()
        issueTracker.unlabel(30, IssueLabel.NEEDS_HUMAN, WRITER, at = Instant.now().minusSeconds(60))
        repeat(2) { keep() }
        assertEquals(emptySet<IssueLabel>(), issueTracker.pullRequests[30])
        val question: Inquiry = ask(InquirySubject.OfTask(TaskId(task)), 30, recommended = 1)
        assertEquals(setOf(IssueLabel.NEEDS_HUMAN), issueTracker.pullRequests[30])
        say(30, "1")
        issueTracker.unlabel(30, IssueLabel.NEEDS_HUMAN, WRITER)
        repeat(2) { keep() }
        assertEquals("1 이것", describe(find(question)))
        assertEquals(emptySet<IssueLabel>(), issueTracker.pullRequests[30])
    }

    @Test
    @DisplayName("닫힌 이슈에 남은 작업의 질문 때문에 1분마다 이슈마다 GitHub를 부르지 않는다")
    fun doesNotPollClosedIssues() {
        (1..5).forEach { askTask(it) }
        issueTracker.open.clear()
        issueTracker.calls.clear()
        repeat(10) { keepNeedsHumanLabels.execute() }
        assertTrue(issueTracker.calls.size <= 10, "10분 동안 ${issueTracker.calls.size}번: ${issueTracker.calls.groupingBy { it.substringBefore(' ') }.eachCount()}")
    }

    // ---- 정상 동작을 확인하는 항목

    @Test
    @DisplayName("화면에서 먼저 답하고 라벨도 뗐으면 화면의 답을 따르고 댓글을 더 달지 않는다")
    fun screenWins() {
        val question: Inquiry = askTask(1)
        say(1, "2")
        unlabel(1)
        answerInquiry.execute(question.id, InquiryChoice.Option(1), viewer)
        val before: Int = comments.written.size
        repeat(3) { keep() }
        assertEquals("1 이것", describe(find(question)))
        assertTrue(comments.written.size <= before + 1)
        assertEquals(emptySet<String>(), issueTracker.open.getValue(1).labels)
    }

    @Test
    @DisplayName("라벨을 뗀 뒤에 물은 질문은 그 라벨로 답하지 않는다. 앞의 질문만 답하고 라벨을 다시 붙인다")
    fun separatesLaterQuestion() {
        val first: Inquiry = askTask(1)
        issueTracker.unlabel(1, IssueLabel.NEEDS_HUMAN, WRITER, at = Instant.now().minusSeconds(150))
        jdbcClient.sql("update reply set sent_at = sent_at - interval 10 minute").update()
        val draft = InquiryDraft(InquirySubject.OfTask(insertTask()), project.ref, 1, InquiryContent.of("무엇으로 할까요?", "배경", listOf("이것", "저것"), 1))
        val second: Inquiry = checkNotNull(transactionTemplate.execute { inquiryDesk.ask(draft) })
        repeat(2) { keep() }
        assertEquals("1 이것", describe(find(first)))
        assertTrue(find(second).isOpen)
        assertEquals(setOf("needs-human"), issueTracker.open.getValue(1).labels)
    }

    @Test
    @DisplayName("라벨부터 떼고 2분 안에 댓글을 쓰면 그 댓글이 답이다. 2분 안에 라벨을 다시 붙이면 아무 답도 하지 않는다")
    fun waitsForComment() {
        val first: Inquiry = askTask(1)
        val second: Inquiry = askTask(2)
        listOf(1, 2).forEach { unlabel(it) }
        keep()
        assertTrue(find(first).isOpen && find(second).isOpen)
        say(1, "2")
        issueTracker.label(2, IssueLabel.NEEDS_HUMAN, WRITER, Instant.now())
        keep()
        assertEquals("2 저것", describe(find(first)))
        assertTrue(find(second).isOpen)
    }

    @Test
    @DisplayName("외부 PR의 승인 요청에는 최종 결정권자가 번호를 쓰고 라벨을 떼도 답한 것으로 보지 않는다. 라벨도 다시 붙이지 않는다")
    fun neverApprovesMergeByLabel() {
        issueTracker.pullRequests[30] = emptySet()
        val content: InquiryContent = InquiryContent.of("병합할까요?", "배경", listOf("병합한다", "병합하지 않는다"), 1)
        val question: Inquiry = checkNotNull(transactionTemplate.execute { inquiryDesk.ask(InquiryDraft(InquirySubject.OfTask(insertTask()), project.ref, 30, content, decider = WRITER)) })
        keep()
        assertEquals(setOf(IssueLabel.NEEDS_HUMAN), issueTracker.pullRequests[30])
        say(30, "1")
        age(30, remove = true)
        repeat(3) { keep() }
        assertTrue(find(question).isOpen)
        assertEquals(emptySet<IssueLabel>(), issueTracker.pullRequests[30])
        assertEquals(1, comments.written.size)
    }

    @Test
    @DisplayName("권한이 없는 사람이 라벨을 떼어 거절된 뒤, 쓰기 권한자가 라벨을 떼면 앞서 쓴 댓글을 답으로 받는다")
    fun acceptsAfterStranger() {
        val question: Inquiry = askTask(1)
        say(1, "2")
        issueTracker.unlabel(1, IssueLabel.NEEDS_HUMAN, "triager")
        keep()
        assertTrue(find(question).isOpen)
        unlabel(1)
        keep()
        assertEquals("2 저것", describe(find(question)))
    }

    @Test
    @DisplayName("GitHub의 목록이 늦어 붙은 라벨이 보이지 않아도 답으로 보지 않는다")
    fun toleratesLateList() {
        val question: Inquiry = askTask(1)
        val issue: OpenIssue = issueTracker.open.getValue(1)
        issueTracker.add(OpenIssue(1, issue.title, issue.author, emptySet(), emptyList(), issue.createdAt))
        repeat(3) { keep() }
        assertTrue(find(question).isOpen)
        assertEquals(1, comments.written.size)
    }

    @Test
    @DisplayName("한 이슈의 호출만 실패해도 다른 이슈의 답을 받고, 실패한 것은 다음에 받는다")
    fun isolatesFailure() {
        val first: Inquiry = askTask(1)
        val second: Inquiry = askTask(2)
        listOf(1, 2).forEach {
            say(it, "2")
            unlabel(it)
        }
        issueTracker.brokenIssues += 1
        keep()
        assertTrue(find(first).isOpen)
        assertEquals("2 저것", describe(find(second)))
        issueTracker.brokenIssues.clear()
        keep()
        assertEquals("2 저것", describe(find(first)))
    }

    private fun hold(number: Int) {
        open(number)
        classifier.answer(NEEDS_INFO)
        pass()
        assertTrue(issueTracker.open.getValue(number).has(IssueLabel.NEEDS_HUMAN))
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
        return checkNotNull(transactionTemplate.execute { inquiryDesk.ask(InquiryDraft(subject, project.ref, number, content)) }).also { keep() }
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

    private fun pass() {
        collectNewIssues.execute()
        startAssignedIssues.execute()
        triageNextIssue.execute()
        keep()
    }

    private fun find(question: Inquiry): Inquiry = checkNotNull(inquiryRepository.find(question.id))

    private fun describe(question: Inquiry): String = question.answer?.let { "${it.option} ${it.text}" } ?: question.status.name

    private fun lastComment(): String = comments.written.last()

    companion object {
        private const val WRITER = "octocat"
        private const val OPERATOR = 1L
        private const val NEEDS_INFO = """{"kind": "BUG", "grade": "T2", "decision": "NEEDS_INFO", "options": ["로그인 화면으로 보고 진행합니다.", "모든 화면을 고칩니다."], "reason": "어느 화면인지 알 수 없습니다."}"""
    }
}
