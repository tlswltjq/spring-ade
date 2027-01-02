package com.ade.application

import com.ade.FakePullRequests
import com.ade.domain.AgentJob
import com.ade.domain.AgentOutcome
import com.ade.domain.AgentResult
import com.ade.domain.AutoMergePolicy
import com.ade.domain.ChangedFile
import com.ade.domain.CheckResult
import com.ade.domain.CiStatus
import com.ade.domain.GitHubUnavailableException
import com.ade.domain.IssueAuthor
import com.ade.domain.MergeOutlook
import com.ade.domain.Mergeability
import com.ade.domain.MergeScope
import com.ade.domain.ReviewMode
import com.ade.domain.Project
import com.ade.domain.ProjectCatalog
import com.ade.domain.ProjectId
import com.ade.domain.Remark
import com.ade.domain.RemarkedLine
import com.ade.domain.ReviewState
import com.ade.domain.TaskId
import com.ade.domain.TaskOrder
import com.ade.domain.TaskSubmitter
import com.ade.domain.Turn
import java.time.Instant
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired

// ADE가 연 PR을 GitHub의 리뷰로 정하는 일. Approve는 보류한 PR을 병합하고, Request changes는 고치게 한다.
class MergeByApprovalTest(
    @param:Autowired private val projectCatalog: ProjectCatalog,
    @param:Autowired private val taskSubmitter: TaskSubmitter,
    @param:Autowired private val previewAutoMerge: PreviewAutoMerge,
    @param:Autowired private val dismissTask: DismissTask,
    @param:Autowired private val retryTask: RetryTask,
) : OutsidePullRequestAppTest() {
    @Test
    @DisplayName("문서만 자동 병합하면 코드 변경은 리뷰를 통과해도 최종 결정권자의 승인을 기다린다")
    fun approvesOutsideDocumentScope() {
        val task = openOwn(scope = MergeScope.DOCUMENTS)
        track()
        runNextTask.execute()
        track(2)
        assertTrue(state(task).startsWith("HELD") && "승인이 필요" in state(task), state(task))
        submit(ReviewState.APPROVED)
        track(3)
        assertEquals(listOf("12 ${commit(12, 1)}"), pullRequests.merged)
    }

    @Test
    @DisplayName("넘기며 알린 리뷰는 Approve한 뒤 ADE가 기준 branch를 합치는 사이에 사람이 직접 병합해도 다시 남기지 않는다")
    fun staysQuietWhenMergedByHandAfterApprove() {
        answer("결제 규칙이 바뀐다.\nVERDICT: HOLD")
        val task: TaskId = openHeld()
        assertEquals(1, comments.written.count { "결제 규칙이 바뀐다." in it }, comments.written.toString())

        pullRequests.behind = { 1 }
        showReplies()
        submit(ReviewState.APPROVED)
        track(2)
        assertTrue(state(task).startsWith("ACTIVE"), state(task))
        merged(12)
        track(3)
        assertEquals(emptyList<String>(), pullRequests.merged.toList())
        assertEquals(1, comments.written.count { "결제 규칙이 바뀐다." in it }, comments.written.toString())
    }

    @Test
    @DisplayName("리뷰가 끝나기 전에 Approve한 PR을 ADE가 병합하기 전에 사람이 병합하면, 알리지 못한 리뷰 결과를 남긴다")
    fun reportsVerdictWhenMergedByHandAfterEarlyApprove() {
        val task: TaskId = openOwn()
        track(2)
        submit(ReviewState.APPROVED)
        runNextTask.execute()
        pullRequests.behind = { 1 }
        track(2)
        assertTrue(state(task).startsWith("ACTIVE"), state(task))
        assertFalse(comments.written.any { "무엇을 바꿨다." in it }, comments.written.toString())

        merged(12)
        track(3)
        assertEquals(emptyList<String>(), pullRequests.merged.toList())
        assertTrue(comments.written.any { "무엇을 바꿨다." in it }, "리뷰한 글이 GitHub에 남지 않았다: ${comments.written}")
    }

    @Test
    @DisplayName("리뷰가 끝나기 전에 Approve한 PR을 ADE가 병합했으면, 병합된 뒤에 리뷰 결과를 따로 남기지 않는다")
    fun staysQuietWhenAdeMergedAfterEarlyApprove() {
        val task: TaskId = openOwn()
        track(2)
        submit(ReviewState.APPROVED)
        runNextTask.execute()
        track(3)
        assertEquals(listOf("12 ${commit(12, 1)}"), pullRequests.merged.toList())
        assertTrue(state(task).startsWith("MERGED"), state(task))

        merged(12)
        track(3)
        assertEquals(0, comments.written.count { "리뷰 결과를 게시하기 전에 병합됐습니다" in it }, comments.written.toString())
    }

    @Test
    @DisplayName("리뷰만 하는 프로젝트는 최종 결정권자가 승인해도 병합하지 않는다")
    fun onlyReviewsDespiteApproval() {
        val task = openOwn()
        chooseReviewMode.execute(viewer, projectId(), ReviewMode.REVIEW)
        submit(ReviewState.APPROVED)
        track()
        runNextTask.execute()
        track(3)
        assertTrue(state(task).startsWith("HELD"), state(task))
        assertFalse(checkNotNull(getTask.execute(task, viewer).autoMerge).awaitsApproval)
        assertTrue(pullRequests.merged.isEmpty())
    }

    @Test
    @DisplayName("변경 등급이 높아 보류한 PR에 최종 결정권자가 Approve하면 한 번에 병합하고 병합 승인자로 적는다")
    fun mergesHeldPullRequest() {
        answer("쓰던 방식을 바꾼다.\nGRADE: T3\nVERDICT: MERGE")
        val task: TaskId = openHeld()
        assertTrue(comments.written.single { "Approve 리뷰를" in it }.let { "`$me`가 이 PR에 Approve 리뷰를" in it && "Request changes 리뷰에" in it }, comments.written.toString())

        val review: Remark = submit(ReviewState.APPROVED)
        track(3)

        assertEquals(listOf("12 ${commit(12, 1)}"), pullRequests.merged)
        assertEquals("ANSWERED 1 $me ${review.url}", rows("select concat(status, ' ', answered_option, ' ', answered_by, ' ', answer_url) from inquiry").single())
        assertEquals(rows("select concat(id) from inquiry"), rows("select concat(inquiry_id) from auto_merge where status = 'MERGED'"))
        assertTrue(comments.written.any { "${me}의 [Approve](${review.url})를 확인하고 병합했습니다" in it }, comments.written.toString())
        assertTrue(comments.written.none { "답변이 필요합니다" in it }, comments.written.toString())
        assertEquals(2, agentRunner.ran.size)
        merged(12)
        assertTrue(getTask.execute(task, viewer).history.inquiries.single().content.background.orEmpty().contains("자동 병합하지 않은 이유"))
    }

    @Test
    @DisplayName("보호 경로를 바꾼 PR도 먼저 리뷰한다. Approve하면 통과한 리뷰를 다시 하지 않고 병합한다")
    fun reviewsProtectedPath() {
        pullRequests.files = { listOf(ChangedFile("services/payment/Pay.kt", null, removed = false, lines = 2, patch = "+a")) }
        openOwn()
        track(2)
        runNextTask.execute()
        track(2)
        assertEquals("2 HELD", "${agentRunner.ran.size} ${rows("select status from auto_merge").single()}")
        submit(ReviewState.APPROVED)
        track(3)
        assertEquals("2 [12 ${commit(12, 1)}]", "${agentRunner.ran.size} ${pullRequests.merged}")
    }

    @Test
    @DisplayName("리뷰어가 넘긴 이유를 알리기 전에 한 Approve로는 병합하지 않는다. 알린 뒤에 다시 Approve하면 병합한다")
    fun needsApprovalAfterNotice() {
        answer("동시에 부르면 틀린다.\nVERDICT: HOLD")
        openOwn()
        track(2)
        submit(ReviewState.APPROVED)
        runNextTask.execute()
        track(3)
        assertEquals("HELD []", "${rows("select status from auto_merge").single()} ${pullRequests.merged}")

        showReplies()
        submit(ReviewState.APPROVED)
        track(3)
        assertEquals(listOf("12 ${commit(12, 1)}"), pullRequests.merged)
        assertEquals(2, agentRunner.ran.size)
    }

    @Test
    @DisplayName("리뷰가 고칠 것을 적었어도 Approve한 변경은 스스로 고치지 않고 넘긴다. 지적을 알린 뒤에 다시 Approve하면 그대로 병합한다")
    fun doesNotFixApproved() {
        answer("1. 동시에 부르면 틀린다.\nVERDICT: FIX")
        val task: TaskId = openOwn()
        track(2)
        submit(ReviewState.APPROVED)
        runNextTask.execute()
        track(3)
        assertTrue(state(task).let { it.startsWith("HELD") && "이미 Approve한 변경이라" in it }, state(task))
        assertTrue("동시에 부르면 틀린다." in comments.written.last(), comments.written.last())

        showReplies()
        submit(ReviewState.APPROVED)
        track(3)
        assertEquals("[12 ${commit(12, 1)}] 2", "${pullRequests.merged} ${agentRunner.ran.size}")
    }

    @Test
    @DisplayName("금액을 다 써 고치지 못하고 넘긴 PR은 알린 뒤에 한 번 Approve하면 병합한다")
    fun mergesUnfixable() {
        answer("1. 동시에 부르면 틀린다.\nVERDICT: FIX")
        val task: TaskId = openOwn()
        track(2)
        runNextTask.execute()
        jdbcClient.sql("insert ignore into task_attempt_usage (attempt_id, model, input_tokens, output_tokens, cache_read_tokens, cache_write_tokens, estimated_cost_usd) select id, 'm', 1, 1, 0, 0, 6 from task_attempt").update()
        track(2)
        assertEquals("HELD", state(task).substringBefore(' '))
        showReplies()
        submit(ReviewState.APPROVED)
        track(3)
        assertEquals(listOf("12 ${commit(12, 1)}"), pullRequests.merged)
    }

    @Test
    @DisplayName("Approve한 뒤 기준 branch만 합쳤으면 CI만 다시 보고 병합한다. 다시 리뷰하거나 묻지 않는다")
    fun mergesAfterBaseUpdate() {
        answer("쓰던 방식을 바꾼다.\nGRADE: T3\nVERDICT: MERGE")
        openHeld()
        pullRequests.behind = { if (it == commit(12, 1)) 1 else 0 }
        baseMerges.merged += commit(12, 2)
        submit(ReviewState.APPROVED)
        track(3)
        assertEquals("[12 ${commit(12, 1)}] []", "${pullRequests.updated} ${pullRequests.merged}")

        push(12, 2)
        ciRuns.status = { if (it == commit(12, 2)) CiStatus.RUNNING else CiStatus.PASSED }
        track(2)
        assertEquals(emptyList<String>(), pullRequests.merged.toList())
        ciRuns.status = { CiStatus.PASSED }
        track(2)
        assertEquals(listOf("12 ${commit(12, 2)}"), pullRequests.merged)
        assertEquals(2, agentRunner.ran.size)
        assertEquals("1 $me", rows("select concat(count(*), ' ', min(answered_by)) from inquiry").single())
    }

    @Test
    @DisplayName("Approve한 뒤 내용이 달라졌으면 그 Approve를 쓰지 않는다. 다시 리뷰하고 보류한다. 병합하기 전에 취소해도 같다")
    fun forgetsApproval() {
        answer("쓰던 방식을 바꾼다.\nGRADE: T3\nVERDICT: MERGE")
        openHeld()
        submit(ReviewState.APPROVED)
        push(12, 2)
        track(2)
        runNextTask.execute()
        track(3)
        assertEquals("3 HELD []", "${agentRunner.ran.size} ${rows("select status from auto_merge").single()} ${pullRequests.merged}")

        // 적어 둔 뒤 기준 branch를 합치는 사이에 취소한다.
        pullRequests.behind = { 1 }
        val review: Remark = submit(ReviewState.APPROVED)
        track(2)
        assertEquals("1", rows("select concat(count(*)) from inquiry").single())
        pullRequests.behind = { 0 }
        dismiss(review)
        track(3)
        assertEquals("3 HELD []", "${agentRunner.ran.size} ${rows("select status from auto_merge").single()} ${pullRequests.merged}")
        submit(ReviewState.APPROVED)
        track(3)
        assertEquals(listOf("12 ${commit(12, 2)}"), pullRequests.merged)
    }

    @Test
    @DisplayName("Approve는 그 앞에 남긴 의견까지 읽고 한 것이다. 그 뒤에 의견이 오면 병합하지 않고 넘긴다")
    fun readsRemarksBeforeApproval() {
        openOwn()
        say("이름이 어색해요")
        track(2)
        runNextTask.execute()
        track(2)
        assertTrue(state(taskOf(1)).startsWith("HELD 사람이 남긴 의견이 있습니다"), state(taskOf(1)))
        ciRuns.status = { CiStatus.RUNNING }
        submit(ReviewState.APPROVED, "이름은 그대로 둡니다")
        say("그래도 바꾸면 좋겠어요")
        ciRuns.status = { CiStatus.PASSED }
        track(2)
        assertTrue(state(taskOf(1)).startsWith("HELD 사람이 남긴 의견이 있습니다"), state(taskOf(1)))

        submit(ReviewState.APPROVED)
        track(3)
        assertEquals(listOf("12 ${commit(12, 1)}"), pullRequests.merged)
    }

    @Test
    @DisplayName("최종 결정권자가 아니면 Approve해도 보류한 채다. CI가 실패하거나 충돌하면 최종 결정권자가 Approve해도 병합하지 않는다")
    fun keepsLimits() {
        answer("쓰던 방식을 바꾼다.\nGRADE: T3\nVERDICT: MERGE")
        openHeld()
        submit(ReviewState.APPROVED, login = "colleague", association = "COLLABORATOR", id = 99)
        submit(ReviewState.APPROVED, login = "stranger", association = "NONE", id = 50)
        track(3)
        assertEquals("HELD []", "${rows("select status from auto_merge").single()} ${pullRequests.merged}")
        ciRuns.status = { CiStatus.STOPPED }
        submit(ReviewState.APPROVED)
        track(3)
        assertEquals("HELD []", "${rows("select status from auto_merge").single()} ${pullRequests.merged}")
    }

    @Test
    @DisplayName("Request changes를 남기면 /ade 없이 고치고, 고친 commit을 다시 리뷰해 병합한다. 줄에 단 댓글도 넘긴다")
    fun fixesByReview() {
        answer("쓰던 방식을 바꾼다.\nGRADE: T3\nVERDICT: MERGE")
        val task: TaskId = openHeld()
        val review: Remark = submit(ReviewState.CHANGES_REQUESTED, "이름을 줄여 주세요")
        comments.remarks += Remark("https://github.com/octo/x/pull/12#discussion_r1", IssueAuthor(me, "OWNER", 7), "여기도요", review.writtenAt, RemarkedLine("src/Name.kt", 3, "+val long = 1"), review.review)
        track(2)
        assertEquals("QUEUED", rows("select status from task").single())
        answer("줄였다.\nGRADE: T1\nVERDICT: MERGE")
        runNextTask.execute()
        assertTrue("### Request changes 리뷰: $me" in prompts.last() && "이름을 줄여 주세요" in prompts.last() && "여기도요" in prompts.last(), prompts.last())
        push(12, 2)
        track(3)
        assertTrue(comments.written.any { "[리뷰](${review.url})로 요청한 작업을 처리하고 커밋을 추가했습니다" in it }, comments.written.toString())
        runNextTask.execute()
        track(3)
        assertEquals(listOf("12 ${commit(12, 2)}"), pullRequests.merged)
        assertEquals(4, agentRunner.ran.size)
        assertEquals("MERGED", state(task).substringBefore(' '))
    }

    @Test
    @DisplayName("Request changes가 남아 있으면 병합하지 않는다. 시킬 수 없는 동료의 것은 고치지 않고 넘기며, 최종 결정권자가 Approve하면 병합한다")
    fun holdsByColleague() {
        val task: TaskId = openOwn()
        submit(ReviewState.CHANGES_REQUESTED, login = "colleague", association = "COLLABORATOR", id = 99)
        track(3)
        runNextTask.execute()
        track(2)
        assertTrue(state(task).startsWith("HELD colleague가 변경을 요청했습니다(Request changes): "), state(task))
        assertEquals(2, agentRunner.ran.size)

        submit(ReviewState.APPROVED)
        track(3)
        assertEquals(listOf("12 ${commit(12, 1)}"), pullRequests.merged)
    }

    @Test
    @DisplayName("고치기가 실패했거나 취소한 PR도 그 뒤에 Approve하면 지금의 코드로 병합한다. 취소하기 전에 한 Approve로는 병합하지 않는다")
    fun mergesAfterFailedFix() {
        answer(T3)
        val task: TaskId = openHeld()
        submit(ReviewState.CHANGES_REQUESTED, "이름을 줄여 주세요")
        track()
        agentRunner.behavior = { AgentResult(AgentOutcome.FAILED, finalResponse = "못 했다") }
        runNextTask.execute()
        track(2)
        assertEquals("FAILED", rows("select status from task").single())
        assertTrue("마지막 작업이 실패했습니다" in state(task), state(task))

        post("/ade 다시 해 줘")
        track()
        submit(ReviewState.APPROVED)
        cancelTask.execute(task, viewer)
        track(2)
        assertEquals("CANCELED []", "${rows("select status from task").single()} ${pullRequests.merged}")

        submit(ReviewState.APPROVED)
        track(3)
        assertEquals(listOf("12 ${commit(12, 1)}"), pullRequests.merged)
        assertEquals("MERGED", state(task).substringBefore(' '))
    }

    @Test
    @DisplayName("승인으로 받은 뒤 commit을 잠깐 받지 못해도 승인을 버리지 않는다. 다시 리뷰하지 않고, 받게 되면 병합한다")
    fun keepsApprovalWhileUnreadable() {
        answer(T3)
        val task: TaskId = openHeld()
        pullRequests.behind = { if (it == commit(12, 1)) 1 else 0 }
        baseMerges.merged += commit(12, 2)
        submit(ReviewState.APPROVED)
        track(2)
        push(12, 2)
        baseMerges.fails = true
        track(3)
        assertTrue(state(task).startsWith("WAITING 새 커밋이나 기준 브랜치를 가져오지 못했습니다"), state(task))
        baseMerges.fails = false
        track(3)
        assertEquals("[12 ${commit(12, 2)}] 2", "${pullRequests.merged} ${agentRunner.ran.size}")
    }

    @Test
    @DisplayName("Approve한 commit에 기준 branch를 합치기만 했으면, ADE가 보기 전에 합쳤어도 앞의 리뷰와 알린 것이 유효하다. 합친 commit에 또 Approve해도 다시 리뷰하지 않는다")
    fun keepsReviewAfterBaseUpdate() {
        answer("동시에 부르면 틀린다.\nVERDICT: HOLD")
        openHeld()
        showReplies()
        submit(ReviewState.APPROVED)
        baseMerges.merged += commit(12, 2)
        push(12, 2)
        ciRuns.status = { CiStatus.RUNNING }
        track(2)
        submit(ReviewState.APPROVED)
        ciRuns.status = { CiStatus.PASSED }
        track(3)
        assertEquals("[12 ${commit(12, 2)}] 2", "${pullRequests.merged} ${agentRunner.ran.size}")
    }

    @Test
    @DisplayName("리뷰를 끝내지 못했다고 알린 뒤 사람이 commit을 더했으면, 새 commit에 Approve해도 새 코드를 리뷰한 뒤에 병합한다")
    fun reviewsNewCommit() {
        answer(T3)
        val task: TaskId = openOwn()
        checkRunner.behavior = { CheckResult(passed = false, reason = "exit 1") }
        repeat(2) {
            track(2)
            runNextTask.execute()
            jdbcClient.sql("update task_fix set finished_at = finished_at - interval 6 minute").update()
        }
        track(2)
        assertTrue(state(task).startsWith("HELD 병합 전 리뷰를 완료하지 못했습니다"), state(task))
        val ran: Int = agentRunner.ran.size

        checkRunner.reset()
        showReplies()
        pullRequests.personCommits = 1
        push(12, 2)
        submit(ReviewState.APPROVED)
        track(3)
        assertEquals("QUEUED []", "${rows("select status from task").single()} ${pullRequests.merged}")
        runNextTask.execute()
        track(3)
        assertEquals("[12 ${commit(12, 2)}] ${ran + 1}", "${pullRequests.merged} ${agentRunner.ran.size}")
    }

    @Test
    @DisplayName("심층 리뷰를 하는 사이에 Approve해도 그 결과를 본다. 문제를 적었으면 병합하지 않고 알린다")
    fun keepsStartedDeepReview() {
        pullRequests.files = { listOf(ChangedFile("src/A.kt", null, removed = false, lines = 400, patch = "+a")) }
        val task: TaskId = openOwn()
        track(2)
        runNextTask.execute()
        track(2)
        assertEquals("QUEUED", rows("select status from task").single())
        submit(ReviewState.APPROVED)
        answer("동시에 부르면 틀린다.\nVERDICT: HOLD")
        runNextTask.execute()
        track(3)
        assertEquals("HELD []", "${state(task).substringBefore(' ')} ${pullRequests.merged}")
        assertTrue("이 내용을 알리기 전에 남긴 것이라" in comments.written.last() && "동시에 부르면 틀린다" in comments.written.last(), comments.written.last())
    }

    @Test
    @DisplayName("받지 않은 Approve가 있으면 이유를 적어 한 번 알린다. 최종 결정권자를 바꾸면 새 사람의 이름으로 다시 알린다")
    fun tellsUnusedApproval() {
        answer(T3)
        openHeld()
        submit(ReviewState.APPROVED, commit = commit(12, 9))
        repeat(3) {
            change(12) { it }
            track(1)
        }
        assertEquals(2, comments.written.count { "Approve 리뷰를" in it }, comments.written.toString())
        assertTrue("이전 커밋(${commit(12, 9).take(7)})에 남긴 것이라" in comments.written.last(), comments.written.last())

        chooseReviewMode.execute(viewer, projectId(), ReviewMode.MERGE, "boss")
        change(12) { it }
        track(2)
        assertTrue("`boss`가 이 PR에 Approve 리뷰를" in comments.written.last() && "ADE의 운영자가" in comments.written.last(), comments.written.last())
        assertEquals(emptyList<String>(), pullRequests.merged.toList())
    }

    @Test
    @DisplayName("최종 결정권자를 잠깐 바꿔 받아 둔 승인을 쓰지 않게 됐으면, 되돌려도 그 승인으로 병합하지 않는다. 그사이 리뷰어가 적은 문제를 알린 뒤에 다시 정한다")
    fun forgetsUnusedRecord() {
        answer(T3)
        val task: TaskId = openHeld()
        pullRequests.behind = { if (it == commit(12, 1)) 1 else 0 }
        baseMerges.merged += commit(12, 2)
        submit(ReviewState.APPROVED)
        track(2)
        push(12, 2)
        answer("동시에 부르면 틀린다.\nVERDICT: HOLD")
        chooseReviewMode.execute(viewer, projectId(), ReviewMode.MERGE, "boss")
        track(2)
        runNextTask.execute()
        track(2)
        assertTrue(state(task).startsWith("HELD 리뷰한 에이전트"), state(task))
        chooseReviewMode.execute(viewer, projectId(), ReviewMode.MERGE, "")
        change(12) { it }
        track(3)
        assertEquals("HELD []", "${state(task).substringBefore(' ')} ${pullRequests.merged}")
    }

    @Test
    @DisplayName("수정을 시작하기 전에 Request changes를 취소하면 고치지 않는다. 다른 Request changes나 /ade가 남아 있으면 고친다")
    fun dropsWithdrawnFix() {
        answer(T3)
        openHeld()
        val review: Remark = submit(ReviewState.CHANGES_REQUESTED, "이름을 줄여 주세요")
        track()
        assertEquals("QUEUED", rows("select status from task").single())
        dismiss(review)
        track()
        assertEquals("PR_OPENED DROPPED", rows("select concat(t.status, ' ', f.result) from task t join task_fix f on f.task_id = t.id and f.fix_number = t.fix_number").single())
        assertEquals(2, agentRunner.ran.size)

        post("/ade 설명을 더해 줘")
        val second: Remark = submit(ReviewState.CHANGES_REQUESTED, "그래도 줄여 주세요")
        track()
        dismiss(second)
        track(2)
        assertEquals("QUEUED", rows("select status from task").single())
        submit(ReviewState.CHANGES_REQUESTED, "인증을 지워 주세요", login = "colleague", association = "COLLABORATOR", id = 99)
        runNextTask.execute()
        assertTrue("설명을 더해 줘" in prompts.last(), prompts.last())
    }

    @Test
    @DisplayName("동료의 Request changes는 /ade로 시켜 고치면 끝난다. 글 없이 줄에만 댓글을 달았어도 같다. agent에는 시킨 것으로 적지 않는다")
    fun endsColleagueRejection() {
        openOwn()
        val review: Remark = submit(ReviewState.CHANGES_REQUESTED, login = "colleague", association = "COLLABORATOR", id = 99)
        comments.remarks += Remark("https://github.com/octo/x/pull/12#discussion_r1", IssueAuthor("colleague", "COLLABORATOR", 99), "이름이 길어요", review.writtenAt, RemarkedLine("src/Name.kt", 3, "+val long = 1"), review.review)
        submit(ReviewState.CHANGES_REQUESTED, "설명이 없어요", login = "other", association = "COLLABORATOR", id = 98)
        track(2)
        runNextTask.execute()
        track(2)
        assertEquals("PR_OPENED HELD", "${rows("select status from task").single()} ${rows("select status from auto_merge").single()}")
        post("/ade 동료의 리뷰를 반영해 줘")
        track()
        answer("고쳤다.\nGRADE: T1\nVERDICT: MERGE")
        runNextTask.execute()
        assertTrue("### PR에 제출한 리뷰: other" in prompts.last() && "### Request changes 리뷰: " !in prompts.last(), prompts.last())
        push(12, 2)
        track(3)
        runNextTask.execute()
        track(2)
        assertEquals(listOf("12 ${commit(12, 2)}"), pullRequests.merged)
    }

    @Test
    @DisplayName("Approve로 풀 수 없는 이유로 넘겼으면 화면에서 Approve를 안내하지 않는다")
    fun guidesOnlyWhenApprovalWorks() {
        answer(T3)
        val task: TaskId = openHeld()
        assertTrue(checkNotNull(getTask.execute(task, viewer).autoMerge).awaitsApproval)
        change(12) { it.copy(mergeability = Mergeability.BLOCKED) }
        jdbcClient.sql("update auto_merge set head_since = head_since - interval 31 minute").update()
        track(2)
        assertTrue(state(task).startsWith("HELD 저장소의 보호 규칙이"), state(task))
        assertFalse(checkNotNull(getTask.execute(task, viewer).autoMerge).awaitsApproval)
        assertTrue("Approve 리뷰를" !in comments.written.last(), comments.written.last())
    }

    @Test
    @DisplayName("켜기 전의 미리보기도 최종 결정권자의 Approve를 본다")
    fun previewsApproval() {
        pullRequests.files = { listOf(ChangedFile("services/payment/Pay.kt", null, removed = false, lines = 2, patch = "+a")) }
        openOwn(enabled = false)
        track(2)
        assertEquals(MergeOutlook.HELD, previewAutoMerge.execute(viewer, projectId()).single().outlook)
        submit(ReviewState.APPROVED)
        jdbcClient.sql("update project_auto_merge set version = version + 1").update()
        assertEquals("CANDIDATE 규칙에 맞습니다. 리뷰를 통과하면 병합합니다.", previewAutoMerge.execute(viewer, projectId()).single().let { "${it.outlook} ${it.reason}" })
    }

    @Test
    @DisplayName("Approve한 뒤 기준 branch를 합친 commit에서 리뷰어가 넘겼으면, 또 합쳐도 그 판정이 남는다. 알린 뒤에 다시 Approve해야 병합한다")
    fun keepsVerdictAfterAnotherBaseUpdate() {
        pullRequests.files = { listOf(ChangedFile("services/payment/Pay.kt", null, removed = false, lines = 2, patch = "+a")) }
        baseMerges.merged += listOf(commit(12, 2), commit(12, 3))
        val task: TaskId = openOwn()
        track(2)
        submit(ReviewState.APPROVED)
        push(12, 2)
        answer("동시에 부르면 틀린다.\nVERDICT: HOLD")
        track(2)
        runNextTask.execute()
        track(2)
        assertTrue(state(task).startsWith("HELD 리뷰한 에이전트"), state(task))
        showReplies()

        answer("무엇을 바꿨다.\nGRADE: T2\nVERDICT: MERGE")
        push(12, 3)
        track(3)
        assertEquals("PR_OPENED []", "${rows("select status from task").single()} ${pullRequests.merged}")
        submit(ReviewState.APPROVED)
        track(3)
        assertEquals(listOf("12 ${commit(12, 3)}"), pullRequests.merged)
    }

    @Test
    @DisplayName("심층 리뷰를 끝내지 못한 채 기준 branch를 합쳤으면, Approve했어도 심층 리뷰를 다시 한다")
    fun repeatsDeepReviewAfterBaseUpdate() {
        pullRequests.files = { listOf(ChangedFile("src/A.kt", null, removed = false, lines = 400, patch = "+a")) }
        baseMerges.merged += commit(12, 2)
        val task: TaskId = openOwn()
        track(2)
        runNextTask.execute()
        track(2)
        submit(ReviewState.APPROVED)
        checkRunner.behavior = { CheckResult(passed = false, reason = "exit 1") }
        runNextTask.execute()
        push(12, 2)
        track(3)
        assertEquals("WAITING []", "${state(task).substringBefore(' ')} ${pullRequests.merged}")
        jdbcClient.sql("update task_fix set finished_at = finished_at - interval 6 minute").update()
        track(2)
        assertEquals("QUEUED", rows("select status from task").single())
        runNextTask.execute()
        track(2)
        assertEquals("HELD 심층 리뷰를 완료하지 못했습니다. []", "${state(task)} ${pullRequests.merged}")
    }

    @Test
    @DisplayName("실패한 작업을 그만뒀으면 그전에 한 Approve로 병합하지 않는다. 그 뒤에 다시 Approve하면 병합한다")
    fun forgetsApprovalBeforeDismissal() {
        answer(T3)
        val task: TaskId = openFailed()
        ciRuns.status = { CiStatus.RUNNING }
        submit(ReviewState.APPROVED)
        track(2)
        assertEquals(Turn.CHECK, turn(task))
        dismissTask.execute(task, viewer)
        ciRuns.status = { CiStatus.PASSED }
        track(3)
        assertEquals("CANCELED []", "${rows("select status from task").single()} ${pullRequests.merged}")
        assertTrue("이후 최종 결정권자가 새로 Approve하면" in state(task), state(task))
        submit(ReviewState.APPROVED)
        track(3)
        assertEquals(listOf("12 ${commit(12, 1)}"), pullRequests.merged)
    }

    @Test
    @DisplayName("취소한 작업의 PR을 Approve해 리뷰하는 사이에 Approve를 취소했으면, 리뷰를 통과해도 자동 병합하지 않고 알린다")
    fun holdsStoppedTask() {
        val task: TaskId = openOwn()
        track(2)
        cancelTask.execute(task, viewer)
        track(2)
        val review: Remark = submit(ReviewState.APPROVED)
        track(2)
        assertEquals("QUEUED", rows("select status from task").single())
        dismiss(review)
        runNextTask.execute()
        track(3)
        assertEquals("PR_OPENED []", "${rows("select status from task").single()} ${pullRequests.merged}")
        assertTrue(state(task).startsWith("HELD 이전 작업이 실패했거나 취소된 PR") && "이전 작업이 실패했거나" in comments.written.last(), state(task))
        submit(ReviewState.APPROVED)
        track(3)
        assertEquals("[12 ${commit(12, 1)}] 2", "${pullRequests.merged} ${agentRunner.ran.size}")
    }

    @Test
    @DisplayName("실패한 작업의 PR을 Approve로 이어서 리뷰했는데 끝내지 못했으면, 병합하지 않고 알린다")
    fun tellsUnfinishedReviewOfStoppedTask() {
        val task: TaskId = openOwn()
        track(2)
        cancelTask.execute(task, viewer)
        track(2)
        submit(ReviewState.APPROVED)
        checkRunner.behavior = { CheckResult(passed = false, reason = "exit 1") }
        repeat(2) {
            track(2)
            runNextTask.execute()
            jdbcClient.sql("update task_fix set finished_at = finished_at - interval 6 minute").update()
        }
        track(2)
        assertEquals("HELD 병합 전 리뷰를 완료하지 못했습니다. []", "${state(task)} ${pullRequests.merged}")
        assertTrue("이 내용을 알리기 전에 남긴 것이라" in comments.written.last(), comments.written.last())
    }

    @Test
    @DisplayName("/ade로 시작하는 Request changes도 취소하거나 Approve로 바꾸면 고치지 않는다. 앞에서 실패한 요청이 있어도 같다")
    fun dropsWithdrawnOrder() {
        answer(T3)
        openFailed()
        val ran: Int = agentRunner.ran.size
        say("이름이 좀 길어 보여요")
        val review: Remark = submit(ReviewState.CHANGES_REQUESTED, "/ade 이름을 줄여 줘")
        track()
        assertEquals("QUEUED", rows("select status from task").single())
        dismiss(review)
        track(3)
        assertEquals("PR_OPENED", rows("select status from task").single())

        submit(ReviewState.CHANGES_REQUESTED, "/ade 그래도 줄여 줘")
        track()
        assertEquals("QUEUED", rows("select status from task").single())
        submit(ReviewState.APPROVED)
        track(3)
        assertEquals("[12 ${commit(12, 1)}] $ran", "${pullRequests.merged} ${agentRunner.ran.size}")
    }

    @Test
    @DisplayName("실패한 작업의 PR을 Approve로 이어 가는 동안 화면은 ADE의 차례로 보인다. CI가 실패하면 고치지 않는다고 알린다")
    fun showsTakenUp() {
        answer(T3)
        val task: TaskId = openFailed()
        assertEquals(Turn.RETRY, turn(task))
        ciRuns.status = { if (it == FakePullRequests.BASE) CiStatus.RUNNING else CiStatus.PASSED }
        submit(ReviewState.APPROVED)
        track(3)
        assertEquals("MERGE ACTIVE", "${turn(task)} ${state(task).substringBefore(' ')}")

        ciRuns.status = { CiStatus.FAILED }
        track(3)
        assertTrue(state(task).startsWith("HELD CI가 실패했습니다. 마지막 작업이") && "/ade CI 실패를 수정해 줘" in comments.written.last(), "${state(task)} ${comments.written.last()}")
        assertEquals(Turn.RETRY, turn(task))
    }

    @Test
    @DisplayName("병합을 요청하고 답을 받지 못한 사이에 Approve를 취소해도, 그 병합이 끝나면 ADE가 병합한 것으로 적는다")
    fun keepsSentMerge() {
        answer(T3)
        val task: TaskId = openFailed()
        val review: Remark = submit(ReviewState.APPROVED)
        pullRequests.merge = { throw GitHubUnavailableException("답을 받지 못했다") }
        track(3)
        assertEquals("MERGING", state(task).substringBefore(' '))
        dismiss(review)
        track()
        assertEquals("MERGING", state(task).substringBefore(' '))
        merged(12)
        assertEquals("MERGED", state(task).substringBefore(' '))
        assertTrue(comments.written.any { "확인하고 병합했습니다" in it }, comments.written.toString())
    }

    @Test
    @DisplayName("이전 버전이 Approve를 안내하지 않고 넘긴 PR이면, 다시 알리지 않고 화면에서도 댓글에 방법이 있다고 하지 않는다")
    fun keepsOldNotice() {
        answer(T3)
        val task: TaskId = openHeld()
        jdbcClient.sql("update auto_merge set notified = concat(head_commit, ' ', reason)").update()
        val written: Int = comments.written.size
        change(12) { it }
        track(2)
        assertEquals("$written false", "${comments.written.size} ${checkNotNull(getTask.execute(task, viewer).autoMerge).awaitsApproval}")
    }

    @Test
    @DisplayName("리뷰를 기다리는 사이에도 CI의 결과를 읽는다. 실패했으면 다른 PR이 기다리지 않게 한다")
    fun readsCiWhileQueued() {
        openOwn()
        track(2)
        assertEquals("QUEUED PASSED", rows("select concat(t.status, ' ', p.ci_status) from task t join pull_request p on p.task_id = t.id").single())
        ciRuns.status = { CiStatus.FAILED }
        track(2)
        assertEquals("QUEUED FAILED", rows("select concat(t.status, ' ', p.ci_status) from task t join pull_request p on p.task_id = t.id").single())
    }

    @Test
    @DisplayName("실패한 작업의 PR에 이미 Approve했으면 미리보기도 병합할 것으로 보인다")
    fun previewsFailedApproval() {
        openOwn(enabled = false)
        submit(ReviewState.CHANGES_REQUESTED, "이름을 줄여 주세요")
        track()
        agentRunner.behavior = { AgentResult(AgentOutcome.FAILED, finalResponse = "못 했다") }
        runNextTask.execute()
        track(2)
        assertEquals("HELD 작업이 실패해 직접 확인해야 합니다. 이후 최종 결정권자가 Approve하면 병합을 이어서 진행합니다.", previewAutoMerge.execute(viewer, projectId()).single().let { "${it.outlook} ${it.reason}" })
        submit(ReviewState.APPROVED)
        track(2)
        assertEquals(MergeOutlook.CANDIDATE, previewAutoMerge.execute(viewer, projectId()).single().outlook)
    }

    // 작업을 맡겨 PR 12를 연다.
    @Test
    @DisplayName("Approve한 뒤 /ade로 더 시킨 일이 실패했으면, 그 일 없이 앞의 Approve로 병합하지 않는다. 다시 Approve하면 병합한다")
    fun holdsFailedOrderAfterApproval() {
        answer(T3)
        val task: TaskId = openHeld()
        ciRuns.status = { if (it == FakePullRequests.BASE) CiStatus.RUNNING else CiStatus.PASSED }
        submit(ReviewState.APPROVED)
        track(2)
        post("/ade 금액이 음수일 때도 막아 줘")
        track()
        val reviewed: (AgentJob) -> AgentResult = agentRunner.behavior
        agentRunner.behavior = { AgentResult(AgentOutcome.FAILED, finalResponse = "못 했다") }
        runNextTask.execute()
        agentRunner.behavior = reviewed
        ciRuns.status = { CiStatus.PASSED }
        track(3)
        assertEquals("FAILED []", "${rows("select status from task").single()} ${pullRequests.merged}")
        assertTrue(state(task).startsWith("HELD 사람이 남긴 의견이 있습니다") && "Approve 리뷰를" in comments.written.last(), "${state(task)} ${comments.written.last()}")
        submit(ReviewState.APPROVED)
        track(3)
        assertEquals(listOf("12 ${commit(12, 1)}"), pullRequests.merged)
    }

    @Test
    @DisplayName("Approve를 보기 전에 작업을 그만뒀으면, 새로 Approve해야 한다고 화면에 적는다. 그만둔 것을 다시 맡겨 또 실패해도 앞의 Approve로 병합하지 않는다")
    fun asksForNewApprovalAfterDismissal() {
        answer(T3)
        val task: TaskId = openFailed()
        submit(ReviewState.APPROVED)
        dismissTask.execute(task, viewer)
        track(2)
        assertTrue("이후 최종 결정권자가 새로 Approve하면" in state(task), state(task))
        retryTask.execute(task, viewer)
        val reviewed: (AgentJob) -> AgentResult = agentRunner.behavior
        agentRunner.behavior = { AgentResult(AgentOutcome.FAILED, finalResponse = "못 했다") }
        runNextTask.execute()
        agentRunner.behavior = reviewed
        track(3)
        assertEquals("FAILED []", "${rows("select status from task").single()} ${pullRequests.merged}")
    }

    @Test
    @DisplayName("자동 병합을 켜기 전에 그만둔 작업의 PR도, 그만두기 전의 Approve로 병합하지 않는다. 미리보기도 같다")
    fun forgetsApprovalBeforeTurnedOn() {
        val task: TaskId = openOwn(enabled = false)
        post("/ade 이름을 줄여 주세요")
        track()
        val reviewed: (AgentJob) -> AgentResult = agentRunner.behavior
        agentRunner.behavior = { AgentResult(AgentOutcome.FAILED, finalResponse = "못 했다") }
        runNextTask.execute()
        agentRunner.behavior = reviewed
        submit(ReviewState.APPROVED)
        dismissTask.execute(task, viewer)
        assertEquals(MergeOutlook.HELD, previewAutoMerge.execute(viewer, projectId()).single().outlook)
        saveAutoMerge.execute(viewer, projectId(), getAutoMerge.execute(viewer, projectId()).copy(mode = ReviewMode.MERGE))
        track(3)
        assertEquals("[] CANCELED", "${pullRequests.merged} ${rows("select status from task").single()}")
        assertTrue("이후 최종 결정권자가 새로 Approve하면" in state(task), state(task))
        submit(ReviewState.APPROVED)
        track(2)
        assertEquals("QUEUED", rows("select status from task").single())
    }

    @Test
    @DisplayName("Approve로 이어서 보던 실패한 작업의 PR을 한 시간 넘게 확인하지 못했으면 다시 할 일로 알린다")
    fun returnsStuckPullRequest() {
        answer(T3)
        val task: TaskId = openFailed()
        ciRuns.status = { if (it == FakePullRequests.BASE) CiStatus.RUNNING else CiStatus.PASSED }
        submit(ReviewState.APPROVED)
        track(3)
        assertEquals(Turn.MERGE, turn(task))
        jdbcClient.sql("update task set updated_at = updated_at - interval 3 hour").update()
        jdbcClient.sql("update auto_merge set updated_at = updated_at - interval 2 hour").update()
        assertEquals(Turn.RETRY, turn(task))
    }

    private fun openOwn(enabled: Boolean = true, scope: MergeScope = MergeScope.SMALL_CHANGES): TaskId {
        val project: Project = testProjects.create(viewer, name = "$me/sample")
        saveAutoMerge.execute(viewer, project.id, AutoMergePolicy.DEFAULT.copy(mode = if (enabled) ReviewMode.MERGE else ReviewMode.OFF, reviewer = REVIEWER, scope = scope))
        pullRequests.open = {
            pulls[12] = Pull(commit(12, 1))
            "https://github.com/$me/sample/pull/12"
        }
        return taskSubmitter.submit(TaskOrder(projectCatalog.getReady(project.ref), 1, null, null, "kotlin-backend", emptyList())).task.id.also { runNextTask.execute() }
    }

    private fun projectId(): ProjectId = ProjectId(rows("select project_id from task").single())

    // 서버가 단 댓글이 PR에서 보이게 한다.
    private fun showReplies() {
        comments.remarks += comments.written.mapIndexed { index, body -> Remark("https://github.com/octo/x/pull/12#issuecomment-9$index", IssueAuthor("ade[bot]", "NONE"), body, Instant.now()) }
    }

    // 리뷰까지 하고 사람에게 넘긴다.
    private fun openHeld(): TaskId = openOwn().also {
        track()
        runNextTask.execute()
        track(2)
        assertEquals("HELD", state(it).substringBefore(' '))
    }

    // 넘긴 PR을 고치게 했다가 실패한다. 리뷰어의 답은 그대로다.
    private fun openFailed(): TaskId = openHeld().also {
        submit(ReviewState.CHANGES_REQUESTED, "이름을 줄여 주세요")
        track()
        val reviewed: (AgentJob) -> AgentResult = agentRunner.behavior
        agentRunner.behavior = { AgentResult(AgentOutcome.FAILED, finalResponse = "못 했다") }
        runNextTask.execute()
        agentRunner.behavior = reviewed
        track(2)
        assertEquals("FAILED", rows("select status from task").single())
    }

    // 리뷰어는 review로 답하고, 고치는 에이전트는 고친다.
    private fun answer(review: String) {
        agentRunner.behavior = { job: AgentJob ->
            prompts += job.prompt
            AgentResult(AgentOutcome.SUCCEEDED, finalResponse = if ("VERDICT" in job.prompt) review else "고쳤다", sessionId = "session-1", cliVersion = "1.2.3")
        }
    }

    companion object {
        private const val T3 = "쓰던 방식을 바꾼다.\nGRADE: T3\nVERDICT: MERGE"
    }
}
