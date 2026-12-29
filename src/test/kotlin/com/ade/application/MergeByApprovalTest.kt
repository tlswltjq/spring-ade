package com.ade.application

import com.ade.domain.AgentJob
import com.ade.domain.AgentOutcome
import com.ade.domain.AgentResult
import com.ade.domain.AutoMergePolicy
import com.ade.domain.ChangedFile
import com.ade.domain.CiStatus
import com.ade.domain.IssueAuthor
import com.ade.domain.Project
import com.ade.domain.ProjectCatalog
import com.ade.domain.Remark
import com.ade.domain.RemarkedLine
import com.ade.domain.ReviewState
import com.ade.domain.TaskId
import com.ade.domain.TaskOrder
import com.ade.domain.TaskSubmitter
import java.time.Instant
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired

// ADE가 연 PR을 GitHub의 리뷰로 정하는 일. Approve는 보류한 PR을 병합하고, Request changes는 고치게 한다.
class MergeByApprovalTest(
    @param:Autowired private val projectCatalog: ProjectCatalog,
    @param:Autowired private val taskSubmitter: TaskSubmitter,
) : OutsidePullRequestAppTest() {
    @Test
    @DisplayName("변경 등급이 높아 보류한 PR에 최종 결정권자가 Approve하면 한 번에 병합하고 병합 승인자로 적는다")
    fun mergesHeldPullRequest() {
        answer("쓰던 방식을 바꾼다.\nGRADE: T3\nVERDICT: MERGE")
        val task: TaskId = openHeld()
        assertTrue(comments.written.single { "자동 병합하지 않았습니다" in it }.let { "`$me`가 이 PR에 Approve 리뷰를" in it && "Request changes 리뷰에" in it }, comments.written.toString())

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
    @DisplayName("보호 경로를 바꿔 리뷰 없이 보류한 PR은 Approve한 뒤 리뷰를 하고, 통과하면 병합한다. 리뷰가 문제를 적으면 다시 넘긴다")
    fun reviewsProtectedPath() {
        pullRequests.files = { listOf(ChangedFile("services/payment/Pay.kt", null, removed = false, lines = 2, patch = "+a")) }
        openOwn()
        track(2)
        assertEquals("1 HELD", "${agentRunner.ran.size} ${rows("select status from auto_merge").single()}")
        submit(ReviewState.APPROVED)
        track(2)
        runNextTask.execute()
        track(2)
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
        assertTrue(state(taskOf(1)).startsWith("HELD 사람이 남긴 의견이 있습니다"), state(taskOf(1)))
        ciRuns.status = { CiStatus.RUNNING }
        submit(ReviewState.APPROVED, "이름은 그대로 둡니다")
        say("그래도 바꾸면 좋겠어요")
        ciRuns.status = { CiStatus.PASSED }
        track(2)
        assertTrue(state(taskOf(1)).startsWith("HELD 사람이 남긴 의견이 있습니다"), state(taskOf(1)))

        submit(ReviewState.APPROVED)
        track(2)
        runNextTask.execute()
        track(2)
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
        assertTrue(state(task).startsWith("HELD colleague가 변경을 요청했습니다(Request changes): "), state(task))
        assertEquals(1, agentRunner.ran.size)

        submit(ReviewState.APPROVED)
        track(2)
        runNextTask.execute()
        track(2)
        assertEquals(listOf("12 ${commit(12, 1)}"), pullRequests.merged)
    }

    // 작업을 맡겨 PR 12를 연다.
    private fun openOwn(): TaskId {
        val project: Project = testProjects.create(viewer, name = "$me/sample")
        saveAutoMerge.execute(viewer, project.id, AutoMergePolicy.DEFAULT.copy(enabled = true, reviewer = REVIEWER))
        pullRequests.open = {
            pulls[12] = Pull(commit(12, 1))
            "https://github.com/$me/sample/pull/12"
        }
        return taskSubmitter.submit(TaskOrder(projectCatalog.getReady(project.ref), 1, null, null, "kotlin-backend", emptyList())).task.id.also { runNextTask.execute() }
    }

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

    private fun answer(review: String) {
        agentRunner.behavior = { job: AgentJob ->
            prompts += job.prompt
            AgentResult(AgentOutcome.SUCCEEDED, finalResponse = if ("VERDICT" in job.prompt) review else "고쳤다", sessionId = "session-1", cliVersion = "1.2.3")
        }
    }
}
