package com.ade.application

import com.ade.FakePullRequests
import com.ade.domain.AgentOutcome
import com.ade.domain.AgentResult
import com.ade.domain.CiStatus
import com.ade.domain.InquiryChoice
import com.ade.domain.InquiryId
import com.ade.domain.OutsideReview
import com.ade.domain.Project
import com.ade.domain.Remark
import com.ade.domain.Viewer
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test

// 정할 수 있는 사람이 여럿일 때, 한 사람의 거절을 다른 사람이 듣지 못한 채 병합한다고 정하지 않는지 본다. 결정권자는 lead-dev고 화면에서는 운영자가 답한다.
class OutsideRefusalTest : OutsidePullRequestAppTest() {
    @Test
    @DisplayName("받지 못한 거절이 여럿이면 모두 알린다. 그 뒤에 쓴 다른 말이나 다른 사람의 1번이 앞의 거절을 가리지 않는다")
    fun tellsEveryRefusal() {
        val refusal = "/ade 2 환불이 두 번 나갑니다"
        listOf<Pair<String, () -> Unit>>(
            "다른 말" to { lead(refusal); lead("/ade 화면 문구도 봐 주세요") },
            "틀린 번호" to { lead(refusal); lead("/ade Q99999 화면 문구도 봐 주세요") },
            "운영자와 결정권자" to { post("/ade ${question().label} 2 환불이 두 번 나갑니다"); lead("/ade 2 배포 중입니다") },
            "운영자만" to { post("/ade ${question().label} 2 환불이 두 번 나갑니다") },
            "운영자가 번호 없이" to { post(refusal) },
            "다른 사람의 1번" to { lead(refusal); post("/ade 1") },
            "여섯 번" to { lead(refusal); repeat(5) { lead("/ade 화면 문구 $it") } },
        ).forEach { (name, say) ->
            clean()
            forget()
            start()
            say()
            settle()
            // 물을 때마다 1번을 누른다. 새 거절이 없으면 곧 병합한다.
            repeat(3) { if (isAsking()) answer(1) }
            assertEquals(1, pullRequests.merged.size, name)
            assertTrue(comments.written.any { "환불이 두 번 나갑니다" in it }, "$name: ${comments.written}")
        }
    }

    @Test
    @DisplayName("거절한 사람이 스스로 1번으로 바꾸면 앞의 거절로 다시 묻지 않는다")
    fun forgetsOwnRefusal() {
        start()
        val asked: String = question().label
        lead("/ade 2 환불이 두 번 나갑니다")
        lead("/ade 1")
        settle()
        assertEquals("1 1", "${pullRequests.merged.size} ${rows("select id from inquiry").size}", asked)
    }

    @Test
    @DisplayName("병합하지 않는다는 답을 받았으면, 그전에 결정권자가 받을 수 없게 쓴 말로 다시 묻지 않는다. 그 뒤에 1번을 쓰면 받은 답을 알리며 다시 묻는다")
    fun keepsAcceptedRefusal() {
        listOf("/ade 병합하지 마세요", "/ade 1번으로 병합해 주세요", "/ade Q99999 1").forEach { body ->
            clean()
            forget()
            start()
            lead(body)
            val asked: InquiryId = question()
            answer(2)
            assertEquals("RETURNED 1", "${status()} ${rows("select id from inquiry").size}", body)
            lead("/ade ${asked.label} 1")
            settle()
            val asking: String = rows("select background from inquiry order by id").last()
            assertTrue("이전에 second-op가 병합하지 않기로 결정한 PR입니다." in asking, "$body: $asking")
        }
    }

    @Test
    @DisplayName("거절한 뒤에 최종 결정권자를 바꾸면 새 사람에게 그 말을 알린다. 아무도 듣지 않았으면 리뷰를 다시 통과해도 병합하지 않는다")
    fun tellsNewDecider() {
        listOf(false, true).forEach { answersFirst ->
            clean()
            forget()
            val project: Project = start()
            lead("/ade 2 환불이 두 번 나갑니다")
            if (answersFirst) answer(1)
            chooseOutsideReview.execute(viewer, project.id, OutsideReview.MERGE, "other-dev")
            say("/ade 확인했습니다", login = AUTHOR, association = "NONE")
            settle()
            assertTrue(isAsking() && "환불이 두 번 나갑니다" in comments.written.last(), comments.written.last())
            post("/ade ${question().label} 1", login = "other-dev", association = "COLLABORATOR", id = 56)
            settle()
            assertEquals(1, pullRequests.merged.size)
        }
    }

    @Test
    @DisplayName("거절을 들은 사람이 글로 답했으면 거절을 물린 것이 아니다. 리뷰를 통과해도 묻는다. 결정권자의 말을 운영자가 글로 전하면 바로 리뷰한다")
    fun asksAfterRelayedWords() {
        start()
        lead("/ade 화면 문구도 봐 주세요")
        track()
        answerInquiry.execute(question(), InquiryChoice.Text("화면 문구도 봐 주세요. lead-dev의 말입니다"), other)
        track(2)
        assertEquals("QUEUED 1", "${rows("select status from task").single()} ${rows("select id from inquiry").size}")
        settle()
        assertTrue("화면 문구도 봐 주세요" in prompts.last(), prompts.last())
        assertEquals("true 0", "${isAsking()} ${pullRequests.merged.size}")
        answer(1)
        assertEquals("1 2", "${pullRequests.merged.size} ${rows("select id from inquiry").size}")
    }

    @Test
    @DisplayName("답을 기다리는 질문이 없을 때 번호 없이 까닭을 붙인 2번도 거절이다. 리뷰어에게 넘기고, 통과해도 묻는다")
    fun hearsReasonedRefusal() {
        start()
        push(12, 2)
        track(2)
        lead("/ade 2 환불이 두 번 나갑니다")
        settle()
        assertTrue("환불이 두 번 나갑니다" in prompts.last(), prompts.last())
        assertTrue(isAsking() && "lead-dev가 이전에 작성한 답변(2 환불이 두 번 나갑니다)은 반영되지 않았습니다." in comments.written.last(), comments.written.last())
        answer(1)
        assertEquals(1, pullRequests.merged.size)
    }

    @Test
    @DisplayName("글로 한 답을 넘긴 리뷰를 끝내지 못하면 읽지 못했다고 알린다. 앞 commit의 리뷰가 읽은 것은 그렇게 적지 않는다")
    fun tellsWordsOfFailedReview() {
        start()
        lead("/ade ${question().label} 환불이 두 번 나갑니다")
        track()
        agentRunner.behavior = { AgentResult(AgentOutcome.FAILED, finalResponse = null, sessionId = null, cliVersion = "1.2.3") }
        repeat(2) {
            settle()
            jdbcClient.sql("update task_fix set finished_at = finished_at - interval 6 minute").update()
        }
        settle()
        assertTrue("직접 작성한 답변(환불이 두 번 나갑니다)은 아직 리뷰에 반영되지 않았습니다." in comments.written.last(), comments.written.last())
        clean()
        forget()
        start()
        lead("/ade ${question().label} 환불이 두 번 나갑니다")
        review("환불이 두 번 나간다.\nVERDICT: FIX")
        settle()
        jdbcClient.sql("insert into task_attempt_usage (attempt_id, model, input_tokens, output_tokens, cache_read_tokens, cache_write_tokens, estimated_cost_usd) select id, 'm', 1, 1, 1, 1, 9000 from task_attempt").update()
        push(12, 2)
        settle()
        assertTrue(isAsking())
        assertFalse("아직 리뷰에 반영되지 않았습니다" in comments.written.last(), comments.written.last())
    }

    @Test
    @DisplayName("글로 답했다가 2번으로 바꿔 다시 물은 동안 CI를 다시 돌려도 리뷰하지 않고 묻는다")
    fun asksAfterCiRerun() {
        start()
        val asked: InquiryId = question()
        say("/ade 확인했습니다", login = AUTHOR, association = "NONE")
        track(2)
        lead("/ade ${asked.label} 환불만 확인해 주세요")
        track()
        lead("/ade ${asked.label} 2")
        settle()
        val before: Int = prompts.size
        listOf(CiStatus.FAILED, CiStatus.PASSED).forEach { status ->
            ciRuns.status = { status }
            change(12) { it }
            settle()
        }
        assertEquals("true $before 0", "${isAsking()} ${prompts.size} ${pullRequests.merged.size}")
        assertTrue("환불만 확인해 주세요" in comments.written.last(), comments.written.last())
    }

    @Test
    @DisplayName("쓸 금액이 없어 리뷰하지 못하는 동안 글로 답하면 한 번만 다시 묻고, 거듭 답한 말을 모두 알린다. 1번으로 답하면 그 뒤의 의견을 기다리지 않는다")
    fun endsWithoutBudget() {
        start()
        jdbcClient.sql("insert into task_attempt_usage (attempt_id, model, input_tokens, output_tokens, cache_read_tokens, cache_write_tokens, estimated_cost_usd) select id, 'm', 1, 1, 1, 1, 9000 from task_attempt").update()
        lead("/ade ${question().label} 환불이 두 번 나갑니다")
        settle()
        assertEquals(2, rows("select id from inquiry").size)
        lead("/ade ${question().label} 화면 문구도 봐 주세요")
        settle()
        assertEquals(3, rows("select id from inquiry").size)
        assertTrue("환불이 두 번 나갑니다" in comments.written.last() && "화면 문구도 봐 주세요" in comments.written.last(), comments.written.last())
        ciRuns.status = { if (it == FakePullRequests.BASE) CiStatus.RUNNING else CiStatus.PASSED }
        answer(1)
        say("저는 반대합니다")
        settle()
        ciRuns.status = { CiStatus.PASSED }
        settle()
        assertEquals("1 3", "${pullRequests.merged.size} ${rows("select id from inquiry").size}")
    }

    @Test
    @DisplayName("받은 거절은 새 commit을 리뷰어가 넘겨 물을 때도 알린다. 그 뒤에 앞의 번호로 또 거절하면 화면의 1번으로 바로 병합하지 않는다")
    fun remembersAcceptedRefusal() {
        start()
        val first: InquiryId = question()
        lead("/ade ${first.label} 2")
        settle()
        hold()
        push(12, 2)
        settle()
        assertTrue("이전에 lead-dev가 병합하지 않기로 결정한 PR입니다." in comments.written.last(), comments.written.last())
        lead("/ade ${first.label} 2")
        track()
        answer(1)
        assertEquals("true 0", "${isAsking()} ${pullRequests.merged.size}")
        answer(1)
        assertEquals(1, pullRequests.merged.size)
    }

    @Test
    @DisplayName("거절하는 말을 보고 다시 리뷰해 통과해도, 앞의 리뷰가 넘긴 까닭을 함께 알린다. 거절한 사람이 다른 말로 답해도 거절은 남는다")
    fun keepsHeldReason() {
        start()
        post("/ade 2 환불이 두 번 나갑니다")
        settle()
        assertTrue("환불이 두 번 나갑니다" in comments.written.last() && "결제 규칙이 바뀐다" in comments.written.last(), comments.written.last())
        clean()
        forget()
        start()
        lead("/ade 2 환불이 두 번 나갑니다")
        lead("/ade ${question().label} 화면 문구도 봐 주세요")
        settle()
        assertEquals("true 0", "${isAsking()} ${pullRequests.merged.size}")
    }

    @Test
    @DisplayName("화면에서 1번으로 답한 뒤 결정권자가 번호 없이 까닭을 붙여 거절하면 리뷰하고 한 번만 묻는다")
    fun asksOnceAfterLateRefusal() {
        start()
        ciRuns.status = { if (it == FakePullRequests.BASE) CiStatus.RUNNING else CiStatus.PASSED }
        answer(1)
        lead("/ade 2 환불이 두 번 나갑니다")
        settle()
        assertEquals("true 2", "${isAsking()} ${rows("select id from inquiry").size}")
        assertTrue("환불이 두 번 나갑니다" in comments.written.last(), comments.written.last())
    }

    @Test
    @DisplayName("병합한다고 답한 댓글을 지워도 그 뒤에 쓴 거절을 알린다. 앞의 질문에 글로 한 답을 고쳐 거절로 바꾼 것도 화면의 1번으로 바로 병합하지 않는다")
    fun seesDeletedAndEdited() {
        start()
        lead("/ade ${question().label} 1")
        lead("/ade ${question().label} 2 환불이 두 번 나갑니다")
        ciRuns.status = { CiStatus.RUNNING }
        track()
        comments.remarks.removeAll { it.body.endsWith(" 1") }
        change(12) { it }
        ciRuns.status = { CiStatus.PASSED }
        settle()
        assertTrue(isAsking() && "환불이 두 번 나갑니다" in comments.written.last(), comments.written.last())
        clean()
        forget()
        start()
        val first: InquiryId = question()
        lead("/ade ${first.label} 화면 문구를 확인해 주세요")
        hold()
        settle()
        pass()
        edit("/ade ${first.label} 2 환불이 두 번 나갑니다")
        answer(1)
        settle()
        assertTrue(isAsking() && "환불이 두 번 나갑니다" in comments.written.last(), comments.written.last())
        answer(1)
        assertEquals(1, pullRequests.merged.size)
    }

    @Test
    @DisplayName("받은 답이나 질문에 적은 말을 다른 말로 고치면 고친 글을 알린다. 화면의 1번으로 바로 병합하지 않는다")
    fun tellsEditedWords() {
        listOf("%s 1", "%s 문구만 확인해 주세요", "화면 문구도 봐 주세요").forEach { first ->
            clean()
            forget()
            start()
            lead("/ade ${first.format(question().label)}")
            if (first == "%s 1") ciRuns.status = { if (it == FakePullRequests.BASE) CiStatus.RUNNING else CiStatus.PASSED }
            hold()
            if (first.startsWith("화면")) answer(1) else settle()
            pass()
            edit("/ade ${rows("select concat('Q', max(id)) from inquiry").single()} 환불이 두 번 나갑니다")
            ciRuns.status = { CiStatus.PASSED }
            settle()
            while (isAsking() && "환불이 두 번 나갑니다" !in comments.written.last()) {
                assertEquals(0, pullRequests.merged.size, first)
                answer(1)
                settle()
            }
            assertEquals("true 0", "${isAsking()} ${pullRequests.merged.size}", first)
            answer(1)
            assertEquals(1, pullRequests.merged.size, first)
        }
    }

    @Test
    @DisplayName("받은 거절은 그 뒤에 다른 말을 쓰거나 글로 답해도 남는다. 병합한다는 답이 없으면 묻는다")
    fun tellsAcceptedRefusal() {
        val declined = "이전에 lead-dev가 병합하지 않기로 결정한 PR입니다."
        start()
        val first: InquiryId = question()
        lead("/ade ${first.label} 2")
        track()
        lead("/ade ${first.label} 화면 문구도 봐 주세요")
        push(12, 2)
        settle()
        assertTrue(declined in comments.written.last() && "화면 문구도 봐 주세요" in comments.written.last(), comments.written.last())
        answerInquiry.execute(question(), InquiryChoice.Text("문구를 확인해 주세요"), viewer)
        settle()
        assertEquals("true 0", "${isAsking()} ${pullRequests.merged.size}")
        assertTrue(declined in comments.written.last(), comments.written.last())
        answer(1)
        assertEquals(1, pullRequests.merged.size)
    }

    // 리뷰어가 넘겨 lead-dev에게 물은 데까지 한다. 다음 리뷰부터는 통과한다.
    private fun start(): Project {
        val project: Project = turnOn()
        chooseOutsideReview.execute(viewer, project.id, OutsideReview.MERGE, "lead-dev")
        hold()
        open(12)
        track()
        pass()
        return project
    }

    // 더 할 것이 없을 때까지 보고 리뷰한다.
    private fun settle() = repeat(3) {
        change(12) { it }
        track(2)
        if (rows("select status from task").single() == "QUEUED") runNextTask.execute()
    }

    private fun lead(body: String) = post(body, login = "lead-dev", association = "COLLABORATOR", id = 55)

    private val other: Viewer get() = Viewer(viewer.userId, viewer.workspaceId, viewer.gitHubUserId, "second-op")

    // PR에 쓴 적이 없는 다른 운영자가 화면에서 답한다.
    private fun answer(number: Int) {
        answerInquiry.execute(question(), InquiryChoice.Option(number), other)
        settle()
    }

    // 마지막에 쓴 댓글을 고친다. 쓴 때는 그대로다.
    private fun edit(body: String) {
        val old: Remark = comments.remarks.last()
        comments.remarks[comments.remarks.lastIndex] = Remark(old.url, old.author, body, old.writtenAt)
        change(12) { it }
    }

    private fun isAsking(): Boolean = rows("select status from inquiry").any { it == "OPEN" }

    private fun status(): String = state(taskOf(12)).substringBefore(' ')
}
