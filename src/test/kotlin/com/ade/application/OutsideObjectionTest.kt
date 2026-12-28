package com.ade.application

import com.ade.FakePullRequests
import com.ade.domain.AgentJob
import com.ade.domain.AgentOutcome
import com.ade.domain.AgentResult
import com.ade.domain.ChangedFile
import com.ade.domain.CiStatus
import com.ade.domain.GitHubUnavailableException
import com.ade.domain.InquiryChoice
import com.ade.domain.InquiryId
import com.ade.domain.MergeResult
import com.ade.domain.OutsideReview
import com.ade.domain.PostedComment
import com.ade.domain.Project
import com.ade.domain.Remark
import com.ade.domain.TaskId
import java.time.Instant
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test

// 병합하지 말라는 말은 어떻게 써도 지나치지 않고, 병합하라는 답은 답한 사람이 들은 것에만 쓰는지 본다. 그러면서도 같은 것을 끝없이 묻지 않아야 한다.
class OutsideObjectionTest : OutsidePullRequestAppTest() {
    @Test
    @DisplayName("곧 병합한다고 알린 뒤에 결정권자가 거둔 질문이나 없는 번호에 2번으로 답하면 다시 묻는다. 새 commit을 push해도 잊지 않는다")
    fun hearsUnacceptedAnswers() {
        listOf("/ade QQ 2", "/ade 2", "/ade Q99999 2 병합하지 마세요", "/ade QQ 배포 중이니 기다려 주세요").forEach {
            clean()
            forget()
            val (task: TaskId, asked: InquiryId) = announce()
            post(it.replace("QQ", asked.label))
            track(2)
            assertTrue(state(task).startsWith("HELD ${me}가 앞에서 쓴 답("), "$it: ${state(task)}")
            push(12, 3)
            runReview()
            baseCi(CiStatus.PASSED)
            track(2)
            assertEquals("HELD []", "${state(task).substringBefore(' ')} ${pullRequests.merged}", it)
            post("/ade ${question().label} 1")
            track(2)
            assertEquals("MERGED null", state(task), it)
        }
    }

    @Test
    @DisplayName("답할 수 없는 동료가 답의 모양으로 쓴 것도 의견이다. 다시 리뷰한다. 병합해도 된다는 말이면 그대로 병합한다")
    fun hearsColleague() {
        val (task: TaskId, asked: InquiryId) = announce()
        post("/ade ${asked.label} 1", login = "colleague", association = "COLLABORATOR", id = 99)
        track(2)
        assertEquals("ACTIVE 기준 브랜치의 CI가 끝나기를 기다립니다.", state(task))
        post("/ade ${asked.label} 배포를 깨뜨립니다", login = "colleague", association = "COLLABORATOR", id = 99)
        runReview()
        assertTrue("배포를 깨뜨립니다" in prompts.last(), prompts.last())
    }

    @Test
    @DisplayName("화면에서 1번을 누른 운영자는 최종 결정권자가 아니어도 GitHub에서 거둘 수 있다")
    fun hearsOperator() {
        val project: Project = turnOn()
        chooseOutsideReview.execute(viewer, project.id, OutsideReview.MERGE, "lead-dev")
        hold()
        val task: TaskId = open(12)
        track()
        val asked: InquiryId = question()
        baseCi(CiStatus.RUNNING)
        answerInquiry.execute(asked, InquiryChoice.Option(1), viewer)
        track()
        post("/ade ${asked.label} 2 잘못 눌렀습니다")
        track()
        baseCi(CiStatus.PASSED)
        track(2)
        assertTrue(state(task).startsWith("HELD ${asked.label}의 답을 받은 뒤 ${me}가 다른 답을 또 적었습니다."), state(task))
        assertEquals(emptyList<String>(), pullRequests.merged.toList())
    }

    @Test
    @DisplayName("1번 뒤에 2번으로 마음을 바꾼 것은 규칙을 저장하거나 새 commit을 push해도 남는다. 답한 댓글을 고쳐도 알아챈다")
    fun keepsChangedMind() {
        val project: Project = turnOn()
        pullRequests.files = { listOf(file("services/payment/Pay.kt")) }
        val task: TaskId = open(12)
        track()
        baseCi(CiStatus.RUNNING)
        post("/ade ${question().label} 1")
        track()
        val old: Remark = comments.remarks.last()
        val edited = Remark(old.url, old.author, old.body.replace(" 1", " 2"), old.writtenAt)
        comments.remarks[comments.remarks.lastIndex] = edited
        comments.posted[comments.posted.lastIndex] = PostedComment(12, isPullRequest = true, edited, Instant.now())
        change(12) { it }
        track(2)
        assertEquals("OPEN", rows("select status from inquiry order by id desc limit 1").single())

        baseCi(CiStatus.PASSED)
        saveAutoMerge.execute(viewer, project.id, getAutoMerge.execute(viewer, project.id).copy(protectedPaths = listOf("services/ledger")))
        track(2)
        assertEquals("HELD []", "${state(task).substringBefore(' ')} ${pullRequests.merged}")
        push(12, 2)
        runReview()
        track(2)
        assertEquals("HELD []", "${state(task).substringBefore(' ')} ${pullRequests.merged}")
        // 다시 물은 것에 답하면 앞의 것은 끝난다.
        post("/ade ${question().label} 1")
        track(2)
        assertEquals("MERGED null", state(task))
    }

    @Test
    @DisplayName("리뷰하는 동안 결정권자가 다른 뜻으로 시킨 것은 그 리뷰가 넘긴 것을 정한 것이 아니다. 다시 리뷰해 통과해도 넘긴 까닭을 알리고 묻는다")
    fun tellsHeldReason() {
        turnOn()
        agentRunner.behavior = { _: AgentJob ->
            post("/ade 화면 문구도 봐 주세요")
            AgentResult(AgentOutcome.SUCCEEDED, finalResponse = "결제 규칙이 바뀐다.\nVERDICT: HOLD", sessionId = "s", cliVersion = "1")
        }
        val task: TaskId = open(12)
        pass()
        runReview()
        track(2)
        assertEquals("HELD []", "${state(task).substringBefore(' ')} ${pullRequests.merged}")
        assertTrue("결제 규칙이 바뀐다" in comments.written.last(), comments.written.last())
        post("/ade ${question().label} 1")
        track(2)
        assertEquals("MERGED null", state(task))
    }

    @Test
    @DisplayName("질문이 열려 있는 동안 다시 한 리뷰가 새 까닭으로 넘기면, 그사이 1번으로 답했어도 새로 묻는다")
    fun asksForNewHold() {
        listOf(false, true).forEach { answers ->
            clean()
            forget()
            turnOn()
            pullRequests.files = { files(11) + file("services/payment/Pay.kt") }
            val task: TaskId = open(12)
            track()
            val asked: InquiryId = question()
            say("/ade 환불 규칙도 함께 바꿨습니다", login = AUTHOR, association = "NONE")
            track(2)
            if (answers) post("/ade ${asked.label} 1")
            track()
            review("환불 금액이 두 배가 된다.\nVERDICT: HOLD")
            runNextTask.execute()
            track(2)
            assertTrue(question() != asked && "환불 금액이 두 배가 된다" in comments.written.last() && "바뀐 파일이 12개라" in comments.written.last(), comments.written.last())
            assertEquals(emptyList<String>(), pullRequests.merged.toList())
            post("/ade ${question().label} 1")
            track(2)
            assertEquals("MERGED null", state(task))
        }
    }

    @Test
    @DisplayName("다시 하는 리뷰를 에이전트가 한 번 끝내지 못해도 받은 답과 열린 질문을 지킨다")
    fun keepsAnswerThroughFailure() {
        turnOn()
        pullRequests.files = { listOf(file("services/payment/Pay.kt")) }
        val task: TaskId = open(12)
        track()
        val asked: InquiryId = question()
        post("/ade ${asked.label} 1")
        say("감사합니다!")
        track(2)
        agentRunner.behavior = { AgentResult(AgentOutcome.FAILED, finalResponse = null, sessionId = null, cliVersion = "1") }
        runNextTask.execute()
        track()
        jdbcClient.sql("update task_fix set finished_at = finished_at - interval 6 minute").update()
        pass()
        runReview()
        track(2)
        assertEquals("MERGED null", state(task))
        assertEquals("ANSWERED", rows("select status from inquiry").single())
    }

    @Test
    @DisplayName("규칙에도 걸렸으면 리뷰어가 넘긴 까닭과 함께 알린다. 답한 뒤에 규칙을 바꿔 새로 걸리면 다시 묻는다")
    fun tellsRuleProblem() {
        val project: Project = turnOn()
        hold()
        pullRequests.files = { listOf(file(".github/workflows/deploy.yml"), file("services/ledger/Ledger.kt")) }
        val task: TaskId = open(12)
        track()
        assertTrue("규칙에도 걸렸습니다. 사람이 보기로 한 파일을 바꿨습니다: `.github/workflows/deploy.yml`" in comments.written.last(), comments.written.last())
        baseCi(CiStatus.RUNNING)
        post("/ade ${question().label} 1")
        track(2)
        assertEquals("ACTIVE 기준 브랜치의 CI가 끝나기를 기다립니다.", state(task))
        saveAutoMerge.execute(viewer, project.id, getAutoMerge.execute(viewer, project.id).copy(protectedPaths = listOf("services/ledger")))
        track()
        assertTrue("`services/ledger/Ledger.kt`" in state(task), state(task))
        baseCi(CiStatus.PASSED)
        post("/ade ${question().label} 1")
        track(2)
        assertEquals("MERGED null", state(task))
    }

    @Test
    @DisplayName("다시 리뷰할 수 없는 PR에 1번으로 답하면, 다른 사람이 말할 때마다 또 묻지 않고 병합한다. 결정권자의 말은 듣는다")
    fun stopsAskingUnreadable() {
        turnOn()
        pullRequests.files = { listOf(ChangedFile("src/Big.kt", null, removed = false, lines = 9_000, patch = "+x\n".repeat(60_000))) }
        list(12)
        track(2)
        val task: TaskId = taskOf(12)
        assertTrue("다른 사람의 의견을 기다리지 않고 병합합니다" in comments.written.last(), comments.written.last())
        post("/ade ${question().label} 1")
        say("잠깐만요", login = me, association = "OWNER")
        track(2)
        assertTrue("새로 달린 의견을 보고 다시 리뷰하려 했지만 하지 못했습니다." in state(task), state(task))
        post("/ade ${question().label} 1")
        say("/ade 확인했습니다", login = AUTHOR, association = "NONE")
        say("감사합니다!")
        track(2)
        assertEquals("MERGED null 2", "${state(task)} ${rows("select id from inquiry").size}")
    }

    @Test
    @DisplayName("합친 뒤에 기준 branch를 되돌려 썼으면 지금의 commit을 새 변경으로 보고 한 번만 다시 묻는다")
    fun asksOnceAfterRewrittenBase() {
        turnOn()
        pullRequests.files = { listOf(ChangedFile("src/Big.kt", null, removed = false, lines = 9_000, patch = "+x\n".repeat(60_000))) }
        list(12)
        track(2)
        val task: TaskId = taskOf(12)
        pullRequests.behind = { head -> if (head == commit(12, 1)) 2 else 0 }
        answerInquiry.execute(question(), InquiryChoice.Option(1), viewer)
        track()
        baseMerges.merged += commit(12, 2)
        ciRuns.status = { if (it == commit(12, 2)) CiStatus.RUNNING else CiStatus.PASSED }
        push(12, 2)
        track(2)
        baseMerges.merged.clear()
        ciRuns.status = { CiStatus.PASSED }
        track(2)
        assertEquals("HELD", state(task).substringBefore(' '))
        answerInquiry.execute(question(), InquiryChoice.Option(1), viewer)
        track(2)
        assertEquals("MERGED null 2", "${state(task)} ${rows("select id from inquiry").size}")
    }

    @Test
    @DisplayName("리뷰를 취소한 PR도 병합하는 동안에는 자리를 지킨다")
    fun waitsForCanceledTask() {
        turnOn()
        hold()
        open(12)
        track()
        say("/ade 다시", login = AUTHOR)
        track(2)
        cancelTask.execute(taskOf(12), viewer)
        track()
        pullRequests.merge = { if (it == 12) throw GitHubUnavailableException("답을 받지 못했다") else MergeResult.Merged(FakePullRequests.MERGE_COMMIT) }
        answerInquiry.execute(question(), InquiryChoice.Option(1), viewer)
        track()
        pass()
        val other: TaskId = open(13)
        track(2)
        assertEquals("MERGING WAITING", "${state(taskOf(12)).substringBefore(' ')} ${state(other).substringBefore(' ')}")
    }

    @Test
    @DisplayName("질문이 열려 있는 동안 결정권자가 번호 없이 쓴 말은 정한 것이 아니다. CI를 다시 돌려 질문을 거둬도 넘긴 까닭과 함께 다시 묻는다")
    fun keepsUnnumberedWords() {
        turnOn()
        hold()
        val task: TaskId = open(12)
        track()
        post("/ade 이번 배포에는 넣지 마세요")
        track()
        assertTrue("질문의 답으로 받지 않았다" in comments.written.last(), comments.written.last())
        say("/ade 다시 봐 주세요", login = AUTHOR, association = "NONE")
        pass()
        runReview()
        ciRuns.status = { CiStatus.FAILED }
        track(2)
        assertEquals("WITHDRAWN", rows("select status from inquiry").single())
        ciRuns.status = { CiStatus.PASSED }
        track(2)
        assertEquals("HELD []", "${state(task).substringBefore(' ')} ${pullRequests.merged}")
        assertTrue("앞의 리뷰가 사람에게 넘긴 것을 아직 정하지 않았습니다." in comments.written.last() && "결제 규칙이 바뀐다" in comments.written.last(), comments.written.last())
        // 새 commit이 통과해도 받지 못한 말이 남아 있다.
        push(12, 2)
        runReview()
        track(2)
        assertTrue("이번 배포에는 넣지 마세요" in state(task), state(task))
        assertEquals(emptyList<String>(), pullRequests.merged.toList())
    }

    @Test
    @DisplayName("병합할 차례를 기다리는 동안 규칙을 더했다가 빼면, 그때 물은 것을 거두고 이어서 병합한다")
    fun withdrawsAfterRuleReverted() {
        val project: Project = turnOn()
        val task: TaskId = open(12)
        baseCi(CiStatus.RUNNING)
        track(2)
        val paths: List<String> = getAutoMerge.execute(viewer, project.id).protectedPaths
        saveAutoMerge.execute(viewer, project.id, getAutoMerge.execute(viewer, project.id).copy(protectedPaths = paths + "src"))
        track(2)
        assertEquals("OPEN", rows("select status from inquiry").single())
        saveAutoMerge.execute(viewer, project.id, getAutoMerge.execute(viewer, project.id).copy(protectedPaths = paths))
        track(2)
        assertEquals("WITHDRAWN ACTIVE", "${rows("select status from inquiry").single()} ${state(task).substringBefore(' ')}")
        baseCi(CiStatus.PASSED)
        track(2)
        assertEquals("MERGED null", state(task))
    }

    // 곧 병합한다고 알리고 기준 branch의 CI를 기다리는 PR. 앞의 commit을 두고 물었다가 거둔 질문이 하나 있다.
    private fun announce(): Pair<TaskId, InquiryId> {
        turnOn()
        hold()
        val task: TaskId = open(12)
        track()
        val asked: InquiryId = question()
        baseCi(CiStatus.RUNNING)
        pass()
        push(12, 2)
        runReview()
        track(2)
        assertEquals("ACTIVE 기준 브랜치의 CI가 끝나기를 기다립니다.", state(task))
        return task to asked
    }

    private fun baseCi(status: CiStatus) {
        ciRuns.status = { if (it == FakePullRequests.BASE) status else CiStatus.PASSED }
    }

    private fun file(path: String) = ChangedFile(path, null, removed = false, lines = 2, patch = "+a")

    private fun files(count: Int): List<ChangedFile> = (1..count).map { file("src/$it.kt") }
}
