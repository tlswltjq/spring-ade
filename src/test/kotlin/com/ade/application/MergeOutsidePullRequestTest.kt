package com.ade.application

import com.ade.FakePullRequests
import com.ade.domain.AutoMergePolicy
import com.ade.domain.AutoMergeState
import com.ade.domain.ChangedFile
import com.ade.domain.CiStatus
import com.ade.domain.GitHubUnavailableException
import com.ade.domain.Inquiry
import com.ade.domain.InquiryChoice
import com.ade.domain.InquiryDesk
import com.ade.domain.InquiryId
import com.ade.domain.InquirySubject
import com.ade.domain.InquiryWithdrawnException
import com.ade.domain.MergeResult
import com.ade.domain.MergeScope
import com.ade.domain.OpenPullRequest
import com.ade.domain.Project
import com.ade.domain.PullRequestSnapshot
import com.ade.domain.PullRequestState
import com.ade.domain.RetryingTransaction
import com.ade.domain.ReviewMode
import com.ade.domain.SettingsRejectedException
import com.ade.domain.TaskId
import com.ade.domain.Turn
import com.ade.storage.ProjectAuditRepository
import com.ade.storage.ProjectRepository
import com.ade.storage.TaskRepository
import java.time.Instant
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.transaction.support.TransactionTemplate

// 밖에서 연 PR을 병합까지 맡았을 때. 판정만 하는 일은 OutsidePullRequestTest가, 최종 결정권자의 답은 OutsideDecisionTest가 본다.
class MergeOutsidePullRequestTest(
    @param:Autowired private val taskRepository: TaskRepository,
    @param:Autowired private val inquiryDesk: InquiryDesk,
    @param:Autowired private val transactionTemplate: TransactionTemplate,
    @param:Autowired private val retryingTransaction: RetryingTransaction,
    @param:Autowired private val projectRepository: ProjectRepository,
    @param:Autowired private val projectAuditRepository: ProjectAuditRepository,
) : OutsidePullRequestAppTest() {
    private var project: Project? = null

    @Test
    @DisplayName("통과하면 무엇을 통과했는지 먼저 댓글로 달고, 그다음에 병합한다. 아무도 부르지 않는다. 병합한 뒤의 CI를 본다")
    fun mergesApproved() {
        turnOn()
        val task: TaskId = open(12)
        trackPullRequests.execute()
        assertEquals("WAITING 병합 가능하다고 판정했습니다. 곧 병합합니다.", state(task))
        assertEquals(Turn.MERGE, turn(task))
        assertEquals(emptyList<String>(), pullRequests.merged.toList())

        // 댓글을 달기 전에는 병합하지 않는다.
        trackPullRequests.execute()
        assertEquals(emptyList<String>(), pullRequests.merged.toList())
        sendReplies.execute()
        trackPullRequests.execute()
        assertEquals("MERGED null", state(task))
        assertEquals(listOf("12 ${commit(12, 1)}"), pullRequests.merged.toList())
        assertEquals("로그인 고치기 (#12)", pullRequests.titles.single())
        val comment: String = comments.written.single()
        assertTrue("판정: 병합 가능" in comment && "순서가 되면 ADE가 자동 병합합니다" in comment && "- GitHub CI" in comment && "`$REVIEWER`의 리뷰" in comment && "변경된 파일 1개, 2줄" in comment, comment)
        assertFalse("@" in comment, comment)

        merged(12)
        assertEquals(Turn.ENDED, turn(task))
        // 막 병합했으면 다른 workflow가 더 돌 수 있어 조금 기다린다.
        jdbcClient.sql("update auto_merge set updated_at = updated_at - interval 11 minute").update()
        track()
        assertEquals("PASSED", rows("select after_status from auto_merge").single())
        assertEquals(emptyList<String>(), checkRunner.ran + workspaceManager.messages)
    }

    @Test
    @DisplayName("병합한다고 알린 뒤 ADE보다 먼저 사람이 병합해도 리뷰 결과를 또 남기지 않는다")
    fun staysQuietWhenMergedByHandAfterNotice() {
        turnOn()
        val task: TaskId = open(12)
        trackPullRequests.execute()
        assertEquals("WAITING 병합 가능하다고 판정했습니다. 곧 병합합니다.", state(task))
        sendReplies.execute()
        assertTrue("판정: 병합 가능" in comments.written.single(), comments.written.toString())

        merged(12)
        track(3)
        assertEquals(emptyList<String>(), pullRequests.merged.toList())
        assertEquals(1, comments.written.size, comments.written.toString())
    }

    @Test
    @DisplayName("최종 결정권자에게 물으며 리뷰를 알렸으면, 답하지 않고 직접 병합해도 리뷰 결과를 또 남기지 않는다")
    fun staysQuietWhenMergedByHandAfterQuestion() {
        turnOn()
        hold()
        open(12)
        track(3)
        assertTrue(comments.written.single().let { "병합할까요?" in it && "결제 규칙이 바뀐다." in it }, comments.written.toString())

        merged(12)
        track(3)
        assertEquals(0, comments.written.count { LATE in it }, comments.written.toString())
        assertEquals(1, comments.written.count { "결제 규칙이 바뀐다." in it }, comments.written.toString())
    }

    @Test
    @DisplayName("물은 뒤에 다시 리뷰해 통과한 결과는 PR에 알린 적이 없다. 사람이 병합하면 그 결과를 한 번 남긴다")
    fun reportsReviewNotShownInQuestion() {
        turnOn()
        hold()
        val task: TaskId = open(12)
        track(3)
        assertEquals(1, comments.written.size, comments.written.toString())

        pass()
        say("/ade 다시 봐 주세요")
        track(2)
        runNextTask.execute()
        track(3)
        assertEquals(listOf("HELD", "APPROVED"), rows("select result from task_fix where task_id = '${task.value}' order by fix_number"))
        assertFalse(comments.written.any { "무엇을 바꿨다." in it }, comments.written.toString())

        merged(12)
        track(3)
        assertEquals(1, comments.written.count { LATE in it && "무엇을 바꿨다." in it }, comments.written.toString())
    }

    @Test
    @DisplayName("ADE가 병합한 밖에서 연 PR에는 리뷰 결과를 따로 남기지 않는다. 물어서 병합한 것도 같다")
    fun staysQuietAfterOwnMerge() {
        turnOn()
        hold()
        val task: TaskId = open(12)
        track(3)
        post("/ade ${question().label} 1")
        track(2)
        assertEquals("MERGED null", state(task))
        merged(12)
        track(3)
        assertEquals(0, comments.written.count { LATE in it }, comments.written.toString())
    }

    @Test
    @DisplayName("ADE가 병합한 다른 PR 때문에 자동 병합을 스스로 중단해도, 그전에 사람이 병합한 PR의 알리지 못한 리뷰 결과는 남긴다")
    fun reportsVerdictWhenAdeHaltsAfterPersonMerged() {
        val project: Project = turnOn()
        val first: TaskId = open(12)
        track()
        assertEquals("MERGED null", state(first))
        review("1. 동시에 부르면 틀린다.\nVERDICT: FIX")
        list(13)
        runReview()
        // 13번은 리뷰 결과를 알리기 전에 사람이 병합했다. 그 뒤에 12번을 병합한 기준 branch의 CI가 실패해 ADE가 자동 병합을 멈춘다.
        change(13) { it.copy(state = PullRequestState.MERGED) }
        pullRequests.listed = pullRequests.listed.filter { it.number != 13 }
        failBase()
        merged(12)
        track(3)
        val policy: AutoMergePolicy = getAutoMerge.execute(viewer, project.id)
        // 사람이 리뷰 설정을 저장한 적은 없다. 서버가 판정만 하도록 바꿨다.
        assertEquals(ReviewMode.REVIEW, policy.mode)
        assertNotNull(policy.haltedReason)
        assertEquals(1, comments.written.count { LATE in it && "1. 동시에 부르면 틀린다." in it }, comments.written.toString())
    }

    @Test
    @DisplayName("물으며 알린 리뷰 글의 가운데에 주석을 여는 표시가 있어도, 직접 병합한 뒤에 리뷰 결과를 또 남기지 않는다")
    fun staysQuietWhenAskedReportHasCommentMark() {
        turnOn()
        // 질문에는 주석을 여는 표시를 바꿔 적어(PullRequestWriter.inquiryAsked) 리뷰어의 글과 달라진다. 물으며 보인 리뷰는 글이 아니라 질문에 적어 둔 것(Inquiry.told)으로 찾는다.
        review("가".repeat(57) + "<!-- 참고 -->\n결제 규칙이 바뀐다.\nVERDICT: HOLD")
        open(12)
        track(3)
        assertTrue(comments.written.single().let { "병합할까요?" in it && "결제 규칙이 바뀐다." in it }, comments.written.toString())

        merged(12)
        track(3)
        assertEquals(0, comments.written.count { LATE in it }, comments.written.toString())
        assertEquals(1, comments.written.count { "결제 규칙이 바뀐다." in it }, comments.written.toString())
    }

    @Test
    @DisplayName("앞 리뷰의 글이 code block을 닫지 않았어도, 두 리뷰를 함께 적어 물었으면 직접 병합한 뒤에 마지막 리뷰의 결과를 또 남기지 않는다")
    fun staysQuietWhenEarlierReviewLeavesCodeBlockOpen() {
        turnOn()
        review("결제 규칙이 바뀐다.\n```kotlin\nval fee = 100\nVERDICT: HOLD")
        val task: TaskId = open(12)
        track(3)
        assertEquals(1, comments.written.size, comments.written.toString())

        review("`@Transactional`이 빠져 결제가 두 번 될 수 있다.\nVERDICT: HOLD")
        say("/ade 다시 봐 주세요")
        track(2)
        runNextTask.execute()
        track(3)
        assertEquals(listOf("HELD", "HELD"), rows("select result from task_fix where task_id = '${task.value}' order by fix_number"))
        // 두 리뷰를 함께 적어 다시 물었다.
        assertTrue(comments.written.last().let { "병합할까요?" in it && "val fee = 100" in it && "결제가 두 번 될 수 있다." in it }, comments.written.toString())
        val told: Int = comments.written.count { "결제가 두 번 될 수 있다." in it }

        merged(12)
        track(3)
        assertEquals(0, comments.written.count { LATE in it }, comments.written.toString())
        assertEquals(told, comments.written.count { "결제가 두 번 될 수 있다." in it }, comments.written.toString())
    }

    @Test
    @DisplayName("물으며 알린 리뷰 글이 빈 줄과 주석, code block, 사람을 부르는 말, 이슈를 닫는 말로 시작해도 직접 병합한 뒤에 리뷰 결과를 또 남기지 않는다")
    fun staysQuietWhenAskedReportStartsAwkwardly() {
        turnOn()
        review("\n\n   \n<!-- 숨긴 말 -->\n```kotlin\n@Service class Login\n```\n@octocat Fixes #7 [skip ci]\n결제 규칙이 바뀐다.\nVERDICT: HOLD")
        open(12)
        track(3)
        assertTrue(comments.written.single().let { "병합할까요?" in it && "결제 규칙이 바뀐다." in it }, comments.written.toString())

        merged(12)
        track(3)
        assertEquals(0, comments.written.count { LATE in it }, comments.written.toString())
        assertEquals(1, comments.written.count { "결제 규칙이 바뀐다." in it }, comments.written.toString())
    }

    @Test
    @DisplayName("사람이 정할 것이면 저장소의 주인을 PR에서 불러 묻고 기다린다. 다른 동료의 답은 받지 않는다. 병합한다고 답하면 다시 리뷰하지 않고 병합한다")
    fun asksDecisionMaker() {
        turnOn()
        hold()
        val task: TaskId = open(12)
        track(3)
        sendReplies.execute()
        val asked: InquiryId = question()
        val comment: String = comments.written.single()
        assertTrue("@$me" in comment && "#12의 현재 코드를 병합할까요?" in comment && "결제 규칙이 바뀐다." in comment && "1. 지금 코드를 병합한다" in comment && "2. 병합하지 않는다" in comment && "/ade ${asked.label}" in comment, comment)
        assertEquals(Turn.ANSWER, turn(task))
        assertEquals(listOf(asked), getInbox.execute(viewer).questions.map { it.inquiry.id })
        assertEquals(emptyList<TaskId>(), getInbox.execute(viewer).reviews.map { it.task.id })

        post("/ade ${asked.label} 1", login = "colleague", association = "COLLABORATOR", id = 99)
        track(2)
        sendReplies.execute()
        assertTrue("최종 결정권자(`$me`)만 답변할 수 있습니다" in comments.written.last(), comments.written.last())
        assertEquals("OPEN", rows("select status from inquiry").single())
        assertEquals(emptyList<String>(), pullRequests.merged.toList())

        post("/ade ${asked.label} 1")
        track(2)
        assertEquals("MERGED null", state(task))
        assertEquals(1, agentRunner.ran.size)
        merged(12)
        assertEquals(asked, getTask.execute(task, viewer).autoMerge?.inquiryId)
    }

    @Test
    @DisplayName("리뷰어가 적은 PR과 관계없는 문제는 등록할 이슈로 적고, 판정과 댓글에는 넣지 않는다. 사람이 정해야 시작한다")
    fun recordsUnrelatedFinding() {
        turnOn()
        fun finding(title: String): String = "```ade-finding\n{\"title\": \"$title\", \"body\": \"본문\", \"evidence\": [\"src/Logout.kt:3 여기\"]}\n```"
        // 판정 뒤에 많이 적어, 등록하지 못한 것의 제목이 남아도 판정을 읽는다.
        review("살펴보았다.\n\n${finding("로그아웃이 세션을 지우지 않는다")}\n\nGRADE: T2\nVERDICT: MERGE\n\n${(1..3).joinToString("\n") { finding("다른 문제 $it") }}")
        val task: TaskId = open(12)
        track(3)
        assertTrue("# 이 PR과 관계없는 문제를 찾았을 때" in prompts.single() && prompts.single().indexOf("관계없는 문제를 찾았을 때") < prompts.single().indexOf("# PR #12"), prompts.single())
        sendReplies.execute()
        track()
        assertEquals("MERGED null", state(task))
        val comment: String = comments.written.single()
        assertFalse("로그아웃" in comment || "ade-finding" in comment, comment)
        assertTrue("이슈로 등록하지 않은 문제: 다른 문제 3" in comment, comment)
        assertEquals("로그아웃이 세션을 지우지 않는다 WORK 2 12 PENDING", rows("select concat_ws(' ', title, origin, depth, source_number, status) from filed_issue order by created_at").first())
    }

    @Test
    @DisplayName("병합하지 않는다고 답하면 새 commit을 기다린다. 앞의 답은 새 commit에 쓰지 않는다")
    fun respectsDecline() {
        turnOn()
        hold()
        val task: TaskId = open(12)
        track()
        answerInquiry.execute(question(), InquiryChoice.Option(2, "다음 분기에 한다"), viewer)
        track(3)
        assertEquals("RETURNED ${me}가 병합하지 않기로 결정했습니다. 새 커밋을 push하면 다시 리뷰하고 병합 여부를 새로 확인합니다.", state(task))
        assertEquals(Turn.AUTHOR, turn(task))
        assertEquals(1, agentRunner.ran.size)

        push(12, 2)
        runReview()
        track()
        assertEquals(2, rows("select id from inquiry").size)
        assertEquals("OPEN", rows("select status from inquiry order by id desc limit 1").single())
        assertEquals(emptyList<String>(), pullRequests.merged.toList())
    }

    @Test
    @DisplayName("글로 답하면 그 말을 리뷰어에게 넘겨 다시 리뷰하고, 통과하면 병합한다. 병합하라는 조건이 붙은 답도 그렇게 한다")
    fun reviewsWithDecision() {
        turnOn()
        hold()
        val task: TaskId = open(12)
        track()
        answerInquiry.execute(question(), InquiryChoice.Option(1, "단, 환불 규칙이 그대로일 때만이다"), viewer)
        review("환불 규칙은 그대로다.\nGRADE: T2\nVERDICT: MERGE")
        runReview()
        val prompt: String = prompts.last()
        assertTrue("# 최종 결정권자가 정한 것" in prompt && "환불 규칙이 그대로일 때만이다" in prompt && prompt.indexOf("최종 결정권자가 정한 것") < prompt.indexOf("# PR #12"), prompt)
        assertEquals("1", rows("select concat(budget_after_attempt) from task").single())
        track(2)
        assertEquals("MERGED null", state(task))
        assertEquals(1, rows("select id from inquiry").size)
    }

    @Test
    @DisplayName("리뷰를 통과해도 보호하는 파일을 바꾸면 결정권자에게 묻는다. 너무 길어 리뷰하지 못한 것과 CI가 없는 것도 묻는다")
    fun asksWhenRuleStops() {
        turnOn()
        pullRequests.files = { listOf(ChangedFile("services/payment/Pay.kt", null, removed = false, lines = 2, patch = "+a")) }
        val task: TaskId = open(12)
        track(3)
        sendReplies.execute()
        assertTrue("services/payment/Pay.kt" in comments.written.single() && "무엇을 바꿨다." in comments.written.single(), comments.written.toString())
        assertEquals("HELD", state(task).substringBefore(' '))

        pullRequests.files = { listOf(ChangedFile("src/Big.kt", null, removed = false, lines = 9_000, patch = "+x\n".repeat(60_000))) }
        push(12, 2)
        track(3)
        sendReplies.execute()
        assertEquals(listOf("WITHDRAWN", "OPEN"), rows("select status from inquiry order by id"))
        assertTrue("PR을 나눠서 올리면" in comments.written.last(), comments.written.last())
        assertEquals(1, agentRunner.ran.size)

        pullRequests.files = { listOf(ChangedFile("src/A.kt", null, removed = false, lines = 2, patch = "+a")) }
        ciRuns.status = { null }
        push(12, 3)
        track()
        jdbcClient.sql("update auto_merge set head_since = head_since - interval 31 minute").update()
        runReview()
        track(2)
        assertTrue("실행된 CI가 없습니다." in state(task), state(task))
        // 확인할 CI가 없어 기준 branch를 합치지 않고 바로 병합한다.
        assertTrue("1번을 선택하거나 Approve로 리뷰하면 병합합니다. 2번을 선택하거나" in comments.written.last(), comments.written.last())
        answerInquiry.execute(question(), InquiryChoice.Option(1), viewer)
        // CI가 없으면 기준 branch를 합쳐도 새로 알 수 있는 것이 없어 바로 병합한다.
        pullRequests.behind = { 3 }
        track()
        assertEquals("MERGED null", state(task))
        assertEquals(emptyList<String>(), pullRequests.updated.toList())
    }

    @Test
    @DisplayName("자동 병합 범위가 문서만이면 문서만 바꾼 T1만 묻지 않고 병합한다. 나머지는 까닭을 적어 한 번 묻고, 병합한다고 답하면 다시 묻거나 리뷰하지 않는다")
    fun asksOutOfScope() {
        val project: Project = turnOn()
        saveAutoMerge.execute(viewer, project.id, getAutoMerge.execute(viewer, project.id).copy(scope = MergeScope.DOCUMENTS))
        val document = ChangedFile("docs/guide.md", null, removed = false, lines = 2, patch = "+a")
        val only = "자동 병합 범위가 '문서만'이라서 승인이 필요합니다."

        // 코드를 바꿨다. 커도 깊은 리뷰를 하지 않는다. 사람이 볼 것이다.
        pullRequests.files = { listOf(document, ChangedFile("app/Name.kt", null, removed = false, lines = 400, patch = "+a")) }
        review("말만 바꿨다.\nGRADE: T1\nVERDICT: MERGE")
        val code: TaskId = open(12)
        track(3)
        val comment: String = comments.written.single()
        assertTrue("문서가 아닌 파일을 변경했습니다(`app/Name.kt`). $only" in comment && "말만 바꿨다." in comment, comment)
        assertEquals("HELD", state(code).substringBefore(' '))
        answerInquiry.execute(question(), InquiryChoice.Option(1), viewer)
        track(2)
        assertEquals("MERGED null", state(code))
        assertEquals(1, agentRunner.ran.size)
        assertEquals(1, rows("select id from inquiry").size)
        merged(12)

        // 문서만 바꿨지만 T2다. 파일로는 알 수 없는 까닭이라도 적는다.
        pullRequests.files = { listOf(document) }
        pass()
        val graded: TaskId = open(13)
        track(3)
        assertTrue("등급이 T2(소규모 기능 추가)입니다. $only" in comments.written.last(), comments.written.last())
        answerInquiry.execute(question(), InquiryChoice.Option(1), viewer)
        track(2)
        assertEquals("MERGED null", state(graded))
        merged(13)

        review("오타를 고쳤다.\nGRADE: T1\nVERDICT: MERGE")
        val typo: TaskId = open(14)
        track(3)
        assertEquals("MERGED null", state(typo))
        assertEquals(2, rows("select id from inquiry").size)
    }

    @Test
    @DisplayName("범위를 벗어나 물은 뒤에 범위를 넓히면 질문을 취소하고 병합한다. 범위를 다시 좁혀도, 병합한다고 받은 답이 있으면 다시 묻지 않는다")
    fun followsScopeChange() {
        val project: Project = turnOn()
        fun choose(scope: MergeScope) = saveAutoMerge.execute(viewer, project.id, getAutoMerge.execute(viewer, project.id).copy(scope = scope))
        choose(MergeScope.DOCUMENTS)
        val task: TaskId = open(12)
        track(3)
        assertEquals(listOf("OPEN"), rows("select status from inquiry"))
        choose(MergeScope.SMALL_CHANGES)
        track(3)
        assertEquals("MERGED null", state(task))
        assertEquals(listOf("WITHDRAWN"), rows("select status from inquiry"))
        merged(12)

        // 등급이 높다는 것만 듣고 병합한다고 답했다. 그사이 범위를 좁혔어도, 벗어난 PR에 필요한 승인을 이미 받은 것이다.
        review("기본값이 달라진다.\nGRADE: T3\nVERDICT: MERGE")
        val later: TaskId = open(13)
        track(3)
        val asked: InquiryId = question()
        choose(MergeScope.DOCUMENTS)
        answerInquiry.execute(asked, InquiryChoice.Option(1), viewer)
        track(3)
        assertEquals("MERGED", state(later).substringBefore(' '), state(later))
        assertEquals(2, pullRequests.merged.size)
    }

    @Test
    @DisplayName("판정만 하면 승인 없이 병합하는 PR이 없으므로, 범위를 벗어났다고 적지 않는다")
    fun keepsVerdictWithoutScope() {
        val project: Project = turnOn(ReviewMode.REVIEW)
        saveAutoMerge.execute(viewer, project.id, getAutoMerge.execute(viewer, project.id).copy(scope = MergeScope.DOCUMENTS))
        open(12)
        track(3)
        val comment: String = comments.written.single()
        assertTrue("판정: 병합 가능" in comment && "문서" !in comment, comment)
    }

    @Test
    @DisplayName("기준 branch보다 뒤처졌으면 합치고 CI만 다시 본 뒤 병합한다. 합치기만 한 commit은 다시 리뷰하지 않고, 받은 답도 그대로 쓴다")
    fun updatesBranch() {
        turnOn()
        hold()
        val task: TaskId = open(12)
        track()
        answerInquiry.execute(question(), InquiryChoice.Option(1), viewer)
        pullRequests.behind = { head -> if (head == commit(12, 1)) 2 else 0 }
        track()
        assertEquals(listOf("12 ${commit(12, 1)}"), pullRequests.updated.toList())
        assertEquals("ACTIVE", state(task).substringBefore(' '))

        // 기다리는 사이에 다른 PR이 먼저 병합되지 않는다.
        pass()
        val other: TaskId = open(13)
        track(2)
        assertEquals("WAITING 병합 가능합니다. 먼저 병합할 PR을 기다립니다.", state(other))
        assertEquals(Turn.MERGE, turn(other))

        baseMerges.merged += commit(12, 2)
        ciRuns.status = { if (it == commit(12, 2)) CiStatus.RUNNING else CiStatus.PASSED }
        push(12, 2)
        track(2)
        assertEquals("ACTIVE CI가 끝나기를 기다립니다.", state(task))
        assertEquals("WAITING", state(other).substringBefore(' '))
        ciRuns.status = { CiStatus.PASSED }
        track()
        assertEquals("12 ${commit(12, 2)}", pullRequests.merged.first())
        assertEquals(2, agentRunner.ran.size)

        merged(12)
        track()
        assertEquals(listOf("12 ${commit(12, 2)}", "13 ${commit(13, 1)}"), pullRequests.merged.toList())
    }

    @Test
    @DisplayName("여럿이 차례를 기다리면 먼저 온 것부터 병합한다. 나중에 온 것이 먼저 읽힐 차례여도 그렇다")
    fun mergesInOrder() {
        turnOn()
        pullRequests.behind = { head -> if (head == commit(12, 1)) 2 else 0 }
        open(12)
        track(2)
        assertEquals("ACTIVE", state(taskOf(12)).substringBefore(' '))
        open(13)
        open(14)
        track(2)
        assertEquals(listOf("WAITING", "WAITING"), listOf(13, 14).map { state(taskOf(it)).substringBefore(' ') })
        jdbcClient.sql("update pull_request set checked_at = case pr_number when 12 then '2026-01-01' when 14 then '2026-01-02' else '2026-01-03' end").update()
        change(12) { it.copy(state = PullRequestState.MERGED) }
        trackPullRequests.execute()
        assertEquals("13 ${commit(13, 1)}", pullRequests.merged.first())
    }

    @Test
    @DisplayName("여럿이 함께 통과했어도 먼저 온 것부터 병합한다")
    fun mergesTogetherInOrder() {
        turnOn()
        listOf(12, 13).forEach { list(it) }
        repeat(3) { submitIssueRequests.execute(); trackPullRequests.execute() }
        repeat(2) { runNextTask.execute() }
        trackPullRequests.execute()
        assertEquals(List(2) { "WAITING ${AutoMergeState.MERGE_SOON}" }, listOf(12, 13).map { state(taskOf(it)) })
        sendReplies.execute()
        jdbcClient.sql("update auto_merge a join pull_request p on p.task_id = a.task_id set a.head_since = if(p.pr_number = 12, '2026-01-01', '2026-01-02')").update()
        jdbcClient.sql("update pull_request set checked_at = if(pr_number = 12, '2026-01-02', '2026-01-01')").update()
        track()
        assertEquals("12 ${commit(12, 1)}", pullRequests.merged.first())
    }

    @Test
    @DisplayName("합친 commit에 다른 변경이 섞였으면 새로 리뷰하고, 앞의 통과와 답을 쓰지 않는다")
    fun reviewsChangedMerge() {
        turnOn()
        hold()
        val task: TaskId = open(12)
        track()
        answerInquiry.execute(question(), InquiryChoice.Option(1), viewer)
        pullRequests.behind = { 1 }
        track()
        push(12, 2)
        track()
        assertEquals("QUEUED", getTask.execute(task, viewer).history.task.status.name)
        assertEquals(emptyList<String>(), pullRequests.merged.toList())
        assertNull(getTask.execute(task, viewer).autoMerge?.inquiryId)
    }

    @Test
    @DisplayName("통과한 뒤 병합하기 전에 의견이 달리면 다시 리뷰한다. 다섯 번을 넘으면 결정권자에게 묻는다")
    fun listensBeforeMerge() {
        turnOn()
        val task: TaskId = open(12)
        trackPullRequests.execute()
        (2..5).forEach { round ->
            say("${round}번째 의견")
            runReview()
            assertTrue("${round}번째 의견" in prompts.last(), prompts.last())
            trackPullRequests.execute()
            assertEquals("WAITING 병합 가능하다고 판정했습니다. 곧 병합합니다.", state(task))
        }
        say("또 있다")
        track(2)
        assertTrue("같은 코드를 이미 5번 리뷰했습니다." in state(task), state(task))
        assertEquals("5 []", "${agentRunner.ran.size} ${pullRequests.merged}")
        answerInquiry.execute(question(), InquiryChoice.Option(1), viewer)
        track()
        assertEquals("MERGED null", state(task))
    }

    @Test
    @DisplayName("모르는 사람의 말과 ADE의 댓글로는 다시 리뷰하지 않는다")
    fun ignoresStrangers() {
        turnOn()
        val task: TaskId = open(12)
        trackPullRequests.execute()
        say("병합하지 마세요", login = "stranger", association = "NONE")
        track()
        assertEquals("MERGED null", state(task))
    }

    @Test
    @DisplayName("GitHub가 병합을 막으면 결정권자를 불러 이유를 알리고, 풀리면 이어서 병합한다")
    fun reportsRefusedMerge() {
        turnOn()
        val task: TaskId = open(12)
        pullRequests.merge = { MergeResult.Refused("At least 1 approving review is required") }
        track(3)
        sendReplies.execute()
        assertTrue(state(task).startsWith("HELD GitHub가 병합을 거절했습니다"), state(task))
        assertTrue("@$me" in comments.written.last() && "아직 완료하지 못했습니다" in comments.written.last() && "approving review" in comments.written.last(), comments.written.toString())
        assertEquals(2, comments.written.size)
        assertEquals(Turn.HELD, turn(task))

        pullRequests.merge = { MergeResult.Merged(FakePullRequests.MERGE_COMMIT) }
        change(12) { it }
        track()
        assertEquals("MERGED null", state(task))
    }

    @Test
    @DisplayName("사용자가 승인한 병합의 롤백 PR에는 승인자와 승인 요청 번호를 표시한다. 조건을 붙인 답변을 다시 리뷰해 병합했으면 표시하지 않는다")
    fun namesApprover() {
        turnOn()
        hold()
        open(12)
        track()
        val asked: InquiryId = question()
        post("/ade ${asked.label} 1")
        track(2)
        failBase()
        merged(12)
        val approved: String = pullRequests.bodies.single()
        assertTrue("PR #12 병합 후" in approved && "- 병합 승인자: `$me`\n- 승인 요청: ${asked.label}\n" in approved && "@" !in approved, approved)

        clean()
        turnOn()
        hold()
        open(12)
        track()
        answerInquiry.execute(question(), InquiryChoice.Option(1, "단, 환불 규칙이 그대로일 때만이다"), viewer)
        pass()
        runReview()
        track(2)
        failBase()
        merged(12)
        val reviewed: String = pullRequests.bodies.single()
        assertTrue("PR #12 병합 후" in reviewed && "병합 승인자" !in reviewed, reviewed)
    }

    @Test
    @DisplayName("승인 요청이 대기 중인 PR을 자동 병합하면 승인 요청을 취소하고 승인자를 기록하지 않는다. 병합을 요청한 뒤에 온 승인도 기록하지 않는다")
    fun mergesWithPendingQuestion() {
        val merged: TaskId = openWithPendingQuestion()
        trackPullRequests.execute()
        assertEquals("MERGED null", state(merged))
        assertEquals("WITHDRAWN", rows("select status from inquiry").single())
        assertNull(getTask.execute(merged, viewer).autoMerge?.inquiryId)

        clean()
        val lost: TaskId = openWithPendingQuestion()
        pullRequests.merge = { throw GitHubUnavailableException("끊겼다") }
        trackPullRequests.execute()
        assertEquals("MERGING 병합하고 있습니다.", state(lost))
        answerInquiry.execute(question(), InquiryChoice.Option(1), viewer)
        merged(12)
        assertEquals("MERGED null", state(lost))
        assertNull(getTask.execute(lost, viewer).autoMerge?.inquiryId)
    }

    @Test
    @DisplayName("자동 병합을 요청하기 직전이나 GitHub가 병합을 거절하는 사이에 병합을 거부하면, 다시 병합하지 않고 거부를 따른다")
    fun followsDeclineWhileMerging() {
        val before: TaskId = openWithPendingQuestion()
        val asked: InquiryId = question()
        pullRequests.behind = {
            pullRequests.behind = { 0 }
            answerInquiry.execute(asked, InquiryChoice.Option(2), viewer)
            0
        }
        track(2)
        assertTrue(state(before).startsWith("RETURNED ${me}가 병합하지 않기로 결정했습니다"), state(before))
        assertEquals(0, pullRequests.merged.size)

        clean()
        val during: TaskId = openWithPendingQuestion()
        val other: InquiryId = question()
        pullRequests.merge = {
            answerInquiry.execute(other, InquiryChoice.Option(2), viewer)
            MergeResult.Refused("Base branch was modified")
        }
        track(2)
        assertTrue(state(during).startsWith("RETURNED ${me}가 병합하지 않기로 결정했습니다"), state(during))
        assertEquals(1, pullRequests.merged.size)
    }

    @Test
    @DisplayName("자동 병합의 응답을 잃은 뒤 사용자가 승인하면 그 승인으로 병합을 다시 요청한다. 그 응답까지 잃어도 승인자를 기록한다")
    fun recordsApprovalAfterLostMerge() {
        val task: TaskId = openWithPendingQuestion()
        val asked: InquiryId = question()
        pullRequests.merge = { throw GitHubUnavailableException("끊겼다") }
        trackPullRequests.execute()
        answerInquiry.execute(asked, InquiryChoice.Option(1), viewer)
        jdbcClient.sql("update auto_merge set updated_at = updated_at - interval 6 minute").update()
        trackPullRequests.execute()
        assertEquals(2, pullRequests.merged.size)
        merged(12)
        assertEquals("MERGED null", state(task))
        assertEquals(asked, getTask.execute(task, viewer).autoMerge?.inquiryId)
    }

    @Test
    @DisplayName("병합 완료를 저장하는 순간에 사용자가 응답해도 deadlock이 생기지 않는다")
    fun savesMergeWhileAnswering() {
        val task: TaskId = openWithPendingQuestion()
        val asked: InquiryId = question()
        val isLocked = CountDownLatch(1)
        var answering: CompletableFuture<Void>? = null
        pullRequests.merge = {
            answering = CompletableFuture.runAsync {
                transactionTemplate.executeWithoutResult {
                    // 응답하는 쪽이 작업만 잠근 사이에 병합 완료를 저장하게 한다.
                    taskRepository.lock(task)
                    isLocked.countDown()
                    Thread.sleep(500)
                    inquiryDesk.answer(asked, InquiryChoice.Option(1), me)
                }
            }
            assertTrue(isLocked.await(10, TimeUnit.SECONDS))
            MergeResult.Merged(FakePullRequests.MERGE_COMMIT)
        }
        trackPullRequests.execute()
        checkNotNull(answering).get(30, TimeUnit.SECONDS)
        assertEquals("MERGED null", state(task))
        assertNull(getTask.execute(task, viewer).autoMerge?.inquiryId)
    }

    @Test
    @DisplayName("PR에 새 커밋이 있거나 기준 브랜치를 합치느라 병합이 미뤄지는 사이에 병합을 거부해도, 승인을 다시 요청하지 않고 거부를 따른다")
    fun followsDeclineWhileDelayed() {
        val moved: TaskId = openWithPendingQuestion()
        val asked: InquiryId = question()
        pullRequests.merge = {
            answerInquiry.execute(asked, InquiryChoice.Option(2), viewer)
            MergeResult.Moved
        }
        track(2)
        assertTrue(state(moved).startsWith("RETURNED ${me}가 병합하지 않기로 결정했습니다"), state(moved))
        assertEquals(listOf("ANSWERED"), rows("select status from inquiry"))
        assertEquals(1, pullRequests.merged.size)

        clean()
        val behind: TaskId = openWithPendingQuestion()
        val other: InquiryId = question()
        pullRequests.behind = {
            pullRequests.behind = { 0 }
            answerInquiry.execute(other, InquiryChoice.Option(2), viewer)
            1
        }
        track(2)
        assertTrue(state(behind).startsWith("RETURNED ${me}가 병합하지 않기로 결정했습니다"), state(behind))
        assertEquals(listOf("ANSWERED"), rows("select status from inquiry"))
        assertEquals(0, pullRequests.merged.size)
    }

    @Test
    @DisplayName("변경이 달라져 처음부터 다시 리뷰하기 시작하는 사이에 승인하면, 그 승인으로 병합하지 않는다")
    fun ignoresApprovalOfEarlierChange() {
        val task: TaskId = openWithPendingQuestion()
        val project: Project = checkNotNull(project)
        val rules: AutoMergePolicy = getAutoMerge.execute(viewer, project.id)
        val asked: InquiryId = question()
        // 기준 브랜치를 합친 커밋이라 같은 변경으로 보았는데, 기준 브랜치가 바뀌어 더는 그렇지 않다.
        saveAutoMerge.execute(viewer, project.id, rules.copy(protectedPaths = rules.protectedPaths + "src"))
        baseMerges.merged += commit(12, 2)
        push(12, 2)
        track(2)
        assertEquals("HELD", state(task).substringBefore(' '), state(task))
        baseMerges.merged.clear()
        saveAutoMerge.execute(viewer, project.id, getAutoMerge.execute(viewer, project.id).copy(protectedPaths = rules.protectedPaths))
        val files: (Int) -> List<ChangedFile> = pullRequests.files
        pullRequests.files = { number ->
            pullRequests.files = files
            answerInquiry.execute(asked, InquiryChoice.Option(1), viewer)
            files(number)
        }
        trackPullRequests.execute()
        assertEquals(listOf("ANSWERED"), rows("select status from inquiry"))
        saveAutoMerge.execute(viewer, project.id, getAutoMerge.execute(viewer, project.id).copy(protectedPaths = rules.protectedPaths + "src"))
        runNextTask.execute()
        track(2)
        assertEquals("HELD", state(task).substringBefore(' '), state(task))
        assertEquals(0, pullRequests.merged.size)
        assertEquals(listOf("ANSWERED", "OPEN"), rows("select status from inquiry order by id"))
    }

    @Test
    @DisplayName("승인 요청을 취소하는 순간에 외부 PR 처리 방식을 바꿔도 설정이 저장된다")
    fun savesPolicyWhileWithdrawing() {
        val task: TaskId = openWithPendingQuestion()
        val project: Project = checkNotNull(project)
        val asked: Inquiry = inquiryDesk.read(question())
        var choosing: CompletableFuture<*>? = null
        retryingTransaction.execute {
            assertTrue(inquiryDesk.isStillOpen(asked))
            // 설정을 바꾸는 쪽이 프로젝트를 잠그고 이 승인 요청을 기다리게 한다.
            choosing = choosing ?: CompletableFuture.runAsync { chooseReviewMode.execute(viewer, project.id, ReviewMode.REVIEW) }
            Thread.sleep(500)
            // MySQL은 바꾼 것이 적은 쪽을 중단한다.
            repeat(20) { projectAuditRepository.append("TEST", "test", Instant.now()) }
            inquiryDesk.withdraw(InquirySubject.OfTask(task))
        }
        checkNotNull(choosing).get(30, TimeUnit.SECONDS)
        assertEquals(ReviewMode.REVIEW, getAutoMerge.execute(viewer, project.id).mode)
        assertEquals(listOf("WITHDRAWN"), rows("select status from inquiry"))
    }

    @Test
    @DisplayName("외부 PR 처리 방식을 바꾸는 순간에 응답하면, 먼저 저장된 쪽을 따르고 응답이 필요 없어졌다고 알린다")
    fun answersWhileSavingPolicy() {
        openWithPendingQuestion()
        val project: Project = checkNotNull(project)
        val asked: InquiryId = question()
        var answering: CompletableFuture<*>? = null
        retryingTransaction.execute {
            projectRepository.lock(project.id)
            answering = answering ?: CompletableFuture.runAsync { answerInquiry.execute(asked, InquiryChoice.Option(1), viewer) }
            Thread.sleep(500)
            repeat(20) { projectAuditRepository.append("TEST", "test", Instant.now()) }
            inquiryDesk.withdrawMergeQuestions(project.id)
        }
        val failure: ExecutionException = assertThrows<ExecutionException> { checkNotNull(answering).get(30, TimeUnit.SECONDS) }
        assertTrue(failure.cause is InquiryWithdrawnException, "$failure")
        assertEquals(listOf("WITHDRAWN"), rows("select status from inquiry"))
    }

    // 병합해도 된다고 알린 뒤 승인 조건을 강화해 승인을 요청하고, 조건을 되돌린다. 다음에 볼 때 자동 병합한다.
    private fun openWithPendingQuestion(): TaskId {
        val project: Project = turnOn().also { this.project = it }
        val policy: AutoMergePolicy = getAutoMerge.execute(viewer, project.id)
        val task: TaskId = open(12)
        track(0)
        saveAutoMerge.execute(viewer, project.id, getAutoMerge.execute(viewer, project.id).copy(protectedPaths = policy.protectedPaths + "src"))
        track(0)
        assertEquals("HELD", state(task).substringBefore(' '), state(task))
        saveAutoMerge.execute(viewer, project.id, getAutoMerge.execute(viewer, project.id).copy(protectedPaths = policy.protectedPaths))
        assertEquals("OPEN", rows("select status from inquiry").single())
        return task
    }

    @Test
    @DisplayName("병합한 뒤 기준 branch의 CI가 실패하면 되돌리는 PR을 열고, 밖에서 연 PR은 판정만 한다. 열린 질문도 거둔다. 다시 고르면 이어 간다")
    fun haltsAfterFailure() {
        val project: Project = turnOn()
        val task: TaskId = open(12)
        track()
        hold()
        val other: TaskId = open(13)
        track()
        assertEquals(Turn.ANSWER, turn(other))
        failBase()
        merged(12)

        val policy: AutoMergePolicy = getAutoMerge.execute(viewer, project.id)
        assertEquals(ReviewMode.REVIEW, policy.mode)
        assertTrue("'판정하고 병합'을 다시 선택해 주세요." in policy.haltedReason.orEmpty(), policy.haltedReason)
        assertEquals(listOf(FakePullRequests.MERGE_COMMIT), revertBranches.reverted.toList())
        assertFalse("병합 승인자" in pullRequests.bodies.single(), pullRequests.bodies.single())
        assertEquals("FAILED", rows("select after_status from auto_merge where task_id = '${task.value}'").single())
        assertEquals(listOf("WITHDRAWN"), rows("select status from inquiry"))
        // 올린 쪽은 ADE의 화면을 보지 못한다. 그 PR에 알린다.
        assertEquals(1, comments.written.count { "기준 브랜치의 CI가 실패해" in it && "롤백 PR을 생성했습니다. ${pullRequests.opened.getValue("ade/revert-${task.value}")}" in it })
        track()
        assertEquals("HELD 담당자의 확인이 필요하다고 판정했습니다.", state(other))

        chooseReviewMode.execute(viewer, project.id, ReviewMode.MERGE)
        assertNull(getAutoMerge.execute(viewer, project.id).haltedReason)
        track()
        assertEquals(listOf("WITHDRAWN", "OPEN"), rows("select status from inquiry order by id"))
    }

    @Test
    @DisplayName("목표의 PR만 병합하도록 바꾸면 외부 PR은 판정만 한다. 병합할지 물은 것은 취소하고, 판정을 댓글로 단다. 모든 PR을 병합하도록 되돌리면 다시 묻는다")
    fun judgesOnlyWithGoalOnly() {
        val project: Project = turnOn()
        hold()
        val task: TaskId = open(12)
        track(3)
        sendReplies.execute()
        val asked: InquiryId = question()

        fun chooseGoalOnly(goalOnly: Boolean) = saveAutoMerge.execute(viewer, project.id, getAutoMerge.execute(viewer, project.id).copy(goalOnly = goalOnly))
        chooseGoalOnly(true)
        assertEquals(listOf("WITHDRAWN"), rows("select status from inquiry"))
        post("/ade ${asked.label} 1")
        track(3)
        sendReplies.execute()
        assertEquals("HELD", state(task).substringBefore(' '))
        assertTrue(comments.written.any { "판정: 담당자 확인 필요" in it }, comments.written.toString())
        assertEquals(emptyList<String>(), pullRequests.merged.toList())

        chooseGoalOnly(false)
        track(3)
        assertEquals(listOf("WITHDRAWN", "OPEN"), rows("select status from inquiry order by id"))
        assertEquals(emptyList<String>(), pullRequests.merged.toList())
    }

    @Test
    @DisplayName("결정권자를 바꾸면 새 사람에게 다시 묻는다. 판정만 하기로 하거나 PR이 닫히면 질문을 거둔다. GitHub의 이름이 아니면 받지 않는다")
    fun changesDecisionMaker() {
        val project: Project = turnOn()
        hold()
        val task: TaskId = open(12)
        track()
        chooseReviewMode.execute(viewer, project.id, ReviewMode.MERGE, "@lead-dev")
        track()
        assertEquals(listOf("$me WITHDRAWN", "lead-dev OPEN"), rows("select concat(decider, ' ', status) from inquiry order by id"))
        // 고르지 않고 저장하면 그대로다.
        chooseReviewMode.execute(viewer, project.id, ReviewMode.REVIEW)
        assertEquals("lead-dev", getAutoMerge.execute(viewer, project.id).decisionMaker)
        assertEquals(0, rows("select id from inquiry where status = 'OPEN'").size)
        track()
        assertEquals("HELD 담당자의 확인이 필요하다고 판정했습니다.", state(task))

        chooseReviewMode.execute(viewer, project.id, ReviewMode.MERGE, "")
        track()
        assertEquals("$me OPEN", rows("select concat(decider, ' ', status) from inquiry order by id desc limit 1").single())
        change(12) { it.copy(state = PullRequestState.CLOSED) }
        track()
        assertEquals(0, rows("select id from inquiry where status = 'OPEN'").size)
        listOf("a b", "-x", "octo/team").forEach { assertThrows<SettingsRejectedException> { chooseReviewMode.execute(viewer, project.id, ReviewMode.MERGE, it) } }
    }

    @Test
    @DisplayName("저장소의 주인이 이 프로젝트를 쓰는 사람이 아니면 프로젝트를 쓰는 사람에게 묻는다")
    fun asksMemberOfOrganization() {
        turnOn(owner = "some-company")
        hold()
        open(12)
        track()
        assertEquals(me, rows("select decider from inquiry").single())
    }

    @Test
    @DisplayName("판정만 하던 PR도 병합까지 맡기면 바로 이어서 병합한다. 다시 리뷰하지 않는다")
    fun mergesAfterTurningOn() {
        val project: Project = turnOn(ReviewMode.REVIEW)
        val task: TaskId = open(12)
        track(3)
        assertEquals("HELD", state(task).substringBefore(' '))
        chooseReviewMode.execute(viewer, project.id, ReviewMode.MERGE)
        track(2)
        assertEquals("MERGED null", state(task))
        assertEquals(1, agentRunner.ran.size)
    }

    @Test
    @DisplayName("병합하기 바로 전에 규칙을 바꾸거나 맡지 않기로 하면 병합하지 않는다")
    fun obeysLastMinuteChange() {
        val project: Project = turnOn()
        val task: TaskId = open(12)
        track(0)
        pullRequests.behind = { chooseReviewMode.execute(viewer, project.id, ReviewMode.REVIEW); 0 }
        trackPullRequests.execute()
        assertEquals(emptyList<String>(), pullRequests.merged.toList())
        track()
        assertEquals("HELD 병합 가능하다고 판정했습니다. 병합은 직접 진행해야 합니다.", state(task))
    }

    @Test
    @DisplayName("CI를 다시 돌리거나 충돌하면 받은 답을 지킨다. 올린 쪽이 고쳐야 하면 열린 질문은 거둔다")
    fun keepsAnswerWhileCiReruns() {
        turnOn()
        hold()
        val task: TaskId = open(12)
        track()
        ciRuns.status = { CiStatus.RUNNING }
        track(2)
        assertEquals("OPEN", rows("select status from inquiry").single())
        ciRuns.status = { CiStatus.FAILED }
        track(2)
        assertEquals("WITHDRAWN", rows("select status from inquiry").single())

        ciRuns.status = { CiStatus.PASSED }
        track(2)
        val again: InquiryId = question()
        ciRuns.status = { CiStatus.FAILED }
        answerInquiry.execute(again, InquiryChoice.Option(1), viewer)
        track(2)
        assertEquals("RETURNED", state(task).substringBefore(' '))
        assertNotNull(getTask.execute(task, viewer).autoMerge?.inquiryId)
        ciRuns.status = { CiStatus.PASSED }
        track(2)
        assertEquals("MERGED null", state(task))
        assertEquals(1, agentRunner.ran.size)
    }

    @Test
    @DisplayName("다른 commit을 넘기거나 고치라고 한 뒤에 앞서 통과한 commit으로 되돌리면 다시 리뷰한다. 병합하지 않기로 한 PR이면 통과해도 묻는다")
    fun reviewsRestoredCommit() {
        turnOn()
        val task: TaskId = open(12)
        hold()
        push(12, 2)
        runReview()
        track()
        answerInquiry.execute(question(), InquiryChoice.Option(2), viewer)
        track(2)
        pass()
        push(12, 1)
        runReview()
        assertTrue("결제 규칙이 바뀐다." in prompts.last() && "병합하지 않는다" in prompts.last(), prompts.last())
        track(2)
        assertTrue("이전에 ${viewer.login}가 병합하지 않기로 결정한 PR입니다." in state(task), state(task))
        assertEquals(emptyList<String>(), pullRequests.merged.toList())
        answerInquiry.execute(question(), InquiryChoice.Option(1), viewer)
        track()
        assertEquals("MERGED null", state(task))
    }

    @Test
    @DisplayName("답을 받은 뒤 합친 commit에 CI가 돌지 않으면 다시 묻는다")
    fun asksAgainWithoutCi() {
        turnOn()
        hold()
        val task: TaskId = open(12)
        track()
        answerInquiry.execute(question(), InquiryChoice.Option(1), viewer)
        pullRequests.behind = { head -> if (head == commit(12, 1)) 2 else 0 }
        track()
        baseMerges.merged += commit(12, 2)
        ciRuns.status = { if (it == commit(12, 2)) null else CiStatus.PASSED }
        push(12, 2)
        track()
        jdbcClient.sql("update auto_merge set head_since = head_since - interval 31 minute").update()
        track(2)
        assertTrue("답변 이후 올라온 커밋에는 실행된 CI가 없습니다." in state(task), state(task))
        answerInquiry.execute(question(), InquiryChoice.Option(1), viewer)
        track()
        assertEquals("MERGED null", state(task))
    }

    @Test
    @DisplayName("기준 branch를 합친 commit을 되돌려도 답을 지킨다. 기준 branch를 되돌려 써서 합친 것이 달라졌으면 새로 리뷰한다")
    fun checksMergedBaseAgain() {
        turnOn()
        hold()
        val task: TaskId = open(12)
        track()
        answerInquiry.execute(question(), InquiryChoice.Option(1), viewer)
        pullRequests.behind = { 2 }
        track()
        baseMerges.merged += commit(12, 2)
        ciRuns.status = { if (it == commit(12, 2)) CiStatus.RUNNING else CiStatus.PASSED }
        push(12, 2)
        track(2)
        push(12, 1)
        track(2)
        assertEquals(listOf("ANSWERED"), rows("select status from inquiry"))
        assertEquals("ACTIVE", state(task).substringBefore(' '))

        push(12, 2)
        track(2)
        baseMerges.merged.clear()
        ciRuns.status = { CiStatus.PASSED }
        pullRequests.behind = { 0 }
        track()
        assertEquals("QUEUED", getTask.execute(task, viewer).history.task.status.name)
        assertEquals(emptyList<String>(), pullRequests.merged.toList())
    }

    @Test
    @DisplayName("바뀐 파일은 보고 있는 commit의 것으로 읽는다. 읽는 사이에 다른 commit으로 바뀌어도 섞이지 않는다. 300개가 넘으면 묻는다")
    fun readsFilesOfCommit() {
        turnOn()
        fun file(path: String) = ChangedFile(path, null, removed = false, lines = 2, patch = "+$path")
        pullRequests.files = { listOf(file("src/Other.kt")) }
        pullRequests.changes = { listOf(file(if (it == commit(12, 1)) "services/payment/Pay.kt" else "src/A.kt")) }
        val task: TaskId = open(12)
        assertTrue("+services/payment/Pay.kt" in prompts.last() && "src/Other.kt" !in prompts.last(), prompts.last())
        track(2)
        assertTrue("services/payment/Pay.kt" in state(task), state(task))

        pullRequests.changes = { (1..300).map { number -> file("src/$number.kt") } }
        push(12, 2)
        track(2)
        assertTrue("PR을 나눠서 올리면" in state(task), state(task))
    }

    @Test
    @DisplayName("한 PR을 읽다가 거듭 실패해도 한 시간이 지나면 다른 PR을 병합한다")
    fun skipsBroken() {
        turnOn()
        val task: TaskId = open(12)
        pullRequests.behind = { head -> if (head == commit(12, 1)) 2 else 0 }
        track(2)
        val other: TaskId = open(13)
        track(2)
        val read: (Int) -> PullRequestSnapshot = pullRequests.read
        pullRequests.read = { if (it == 12) error("읽지 못했다") else read(it) }
        push(12, 2)
        track(2)
        assertEquals("ACTIVE WAITING", "${state(task).substringBefore(' ')} ${state(other).substringBefore(' ')}")
        jdbcClient.sql("update auto_merge set updated_at = updated_at - interval 61 minute").update()
        track()
        assertEquals("MERGED null", state(other))
    }

    @Test
    @DisplayName("차례를 기다리는 동안에는 바뀐 것이 없으면 파일과 댓글을 다시 읽지 않는다")
    fun waitsQuietly() {
        turnOn()
        ciRuns.status = { if (it == FakePullRequests.BASE) CiStatus.FAILED else CiStatus.PASSED }
        (12..14).forEach { open(it) }
        track(3)
        val before: Int = comments.reads.get()
        trackPullRequests.execute()
        // 맨 앞의 것만 읽는다.
        assertEquals(1, comments.reads.get() - before)
    }

    @Test
    @DisplayName("리뷰를 취소한 뒤에도 병합한다고 답하면 병합한다")
    fun mergesAfterCancel() {
        turnOn()
        list(12)
        track(2)
        cancelTask.execute(taskOf(12), viewer)
        pullRequests.files = { listOf(ChangedFile("src/Big.kt", null, removed = false, lines = 9_000, patch = "+x\n".repeat(60_000))) }
        push(12, 2)
        track(2)
        answerInquiry.execute(question(), InquiryChoice.Option(1), viewer)
        track()
        assertEquals("MERGED null", state(taskOf(12)))
    }

    @Test
    @DisplayName("병합의 답을 받은 뒤 저장하기 전에 맡지 않기로 했으면, 병합하는 중으로 남기지 않는다. 사람이 병합한 것을 되돌리지 않는다")
    fun forgetsRefusedMerge() {
        turnOn()
        open(12)
        pullRequests.merge = {
            jdbcClient.sql("update project_auto_merge set mode = 'OFF'").update()
            MergeResult.Refused("At least 1 approving review is required")
        }
        track(2)
        assertEquals(listOf("WAITING"), rows("select status from auto_merge"))
        failBase()
        merged(12)
        assertEquals(emptyList<String>(), revertBranches.reverted.toList())
    }

    @Test
    @DisplayName("닫았다가 다시 연 PR은 통과했어도 묻는다. 닫기 전에 받은 답은 쓰지 않는다")
    fun asksReopened() {
        turnOn()
        hold()
        val task: TaskId = open(12)
        track()
        answerInquiry.execute(question(), InquiryChoice.Option(1), viewer)
        val listed: List<OpenPullRequest> = pullRequests.listed
        pullRequests.listed = emptyList()
        change(12) { it.copy(state = PullRequestState.CLOSED) }
        track()
        pullRequests.listed = listed
        change(12) { it.copy(state = PullRequestState.OPEN) }
        track(2)
        assertEquals(listOf("ANSWERED", "OPEN"), rows("select status from inquiry order by id"))
        assertEquals("HELD", state(task).substringBefore(' '))

        pass()
        say("/ade 다시 봐 주세요", login = AUTHOR)
        runReview()
        track(2)
        assertEquals(emptyList<String>(), pullRequests.merged.toList())
        answerInquiry.execute(question(), InquiryChoice.Option(1), viewer)
        track()
        assertEquals("MERGED null", state(task))
    }

    @Test
    @DisplayName("거절한 이유가 길어 잘라도 글자를 깨뜨리지 않는다. 깨지면 같은 댓글을 거듭 단다")
    fun cutsBetweenCharacters() {
        turnOn()
        val task: TaskId = open(12)
        // 이모지 하나는 char 둘이다. 어디서 잘라도 한쪽은 가운데에 걸린다.
        listOf("", "a").forEachIndexed { index, prefix ->
            pullRequests.merge = { MergeResult.Refused(prefix + "\uD83D\uDE00".repeat(400)) }
            push(12, index + 2)
            runReview()
            track(3)
            val written: Int = comments.written.size
            jdbcClient.sql("update auto_merge set updated_at = updated_at - interval 11 minute").update()
            track(2)
            assertEquals("HELD", state(task).substringBefore(' '))
            assertFalse("?" in state(task), state(task))
            assertEquals(written, comments.written.size)
        }
    }

    @Test
    @DisplayName("PR을 다른 branch로 돌렸으면 병합하기 바로 전에 알아채 병합하지 않는다")
    fun noticesMovedBase() {
        turnOn()
        val task: TaskId = open(12)
        track(0)
        val read: (Int) -> PullRequestSnapshot = pullRequests.read
        // 기준 branch와 견준 뒤에 돌렸다.
        pullRequests.behind = { pullRequests.read = { number -> read(number).on("release") }; 0 }
        track()
        assertEquals(emptyList<String>(), pullRequests.merged.toList())
        assertEquals("RETURNED 프로젝트의 기준 브랜치(`main`)를 대상으로 하는 PR만 리뷰합니다. 이 PR의 대상 브랜치는 `release`입니다.", state(task))
    }

    @Test
    @DisplayName("병합 승인을 받은 뒤 판정만 하도록 바꿨다가 다시 자동 병합을 켜도 이전 승인으로 병합하지 않는다")
    fun ignoresApprovalBeforeModeChange() {
        hold()
        val project: Project = turnOn()
        val task: TaskId = open(12)
        track()
        answerInquiry.execute(question(), InquiryChoice.Option(1), viewer)
        // 답을 보고 병합하기 전에 사람이 병합을 멈췄다.
        chooseReviewMode.execute(viewer, project.id, ReviewMode.REVIEW)
        track(3)
        assertEquals(emptyList<String>(), pullRequests.merged)
        chooseReviewMode.execute(viewer, project.id, ReviewMode.MERGE)
        track(2)
        assertEquals(emptyList<String>(), pullRequests.merged, "멈추기 전에 받은 승인으로 병합했다")
    }

    @Test
    @DisplayName("리뷰를 껐다 켜도 외부 PR에 같은 판정을 다시 댓글로 달거나 다시 리뷰하지 않는다")
    fun doesNotRepeatVerdictAfterModeChange() {
        val project: Project = turnOn(ReviewMode.REVIEW)
        open(12)
        track(2)
        val before: Int = comments.written.size
        repeat(3) {
            listOf(ReviewMode.OFF, ReviewMode.REVIEW).forEach { mode ->
                chooseReviewMode.execute(viewer, project.id, mode)
                track(2)
            }
        }
        assertEquals(before, comments.written.size)
        assertEquals(1, agentRunner.ran.size)
    }

    // 병합한 commit과 기준 branch의 CI가 실패하게 한다. 병합하기 전에 부르면 고쳐질 때까지 기다린다.
    private fun failBase() {
        ciRuns.status = { if (it in setOf(FakePullRequests.MERGE_COMMIT, FakePullRequests.BASE)) CiStatus.FAILED else CiStatus.PASSED }
    }

    private fun PullRequestSnapshot.on(branch: String) = PullRequestSnapshot(state, headCommit, openedAt, endedAt, updatedAt, conflicted, isDraft, branch, mergeability, mergeCommit, title, body, author)

    companion object {
        // 병합된 뒤에 남기는 리뷰 결과의 첫머리(VerdictWriter.afterMerge).
        private const val LATE = "리뷰 결과를 게시하기 전에 병합됐습니다"
    }
}
