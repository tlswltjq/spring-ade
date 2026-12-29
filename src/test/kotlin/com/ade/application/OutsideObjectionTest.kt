package com.ade.application

import com.ade.FakePullRequests
import com.ade.domain.AgentJob
import com.ade.domain.AgentOutcome
import com.ade.domain.AgentResult
import com.ade.domain.AutoMergePolicy
import com.ade.domain.ChangedFile
import com.ade.domain.CiStatus
import com.ade.domain.FixDroppedException
import com.ade.domain.GitHubUnavailableException
import com.ade.domain.InquiryChoice
import com.ade.domain.InquiryId
import com.ade.domain.MergeResult
import com.ade.domain.OutsideReview
import com.ade.domain.PostedComment
import com.ade.domain.Project
import com.ade.domain.PullRequestSnapshot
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
            assertTrue(state(task).startsWith("HELD ${me}가 이전에 작성한 답변("), "$it: ${state(task)}")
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
        assertTrue(state(task).startsWith("HELD ${me}가 ${asked.label}에 기존 답변과 다른 답변을 작성했습니다."), state(task))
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
            assertTrue(question() != asked && "환불 금액이 두 배가 된다" in comments.written.last() && "변경된 파일이 12개로" in comments.written.last(), comments.written.last())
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
        assertTrue("프로젝트의 자동 병합 규칙도 충족하지 못했습니다. 보호 경로의 파일을 변경했습니다: `.github/workflows/deploy.yml`" in comments.written.last(), comments.written.last())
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
        assertTrue("다른 의견을 기다리지 않고 병합합니다" in comments.written.last(), comments.written.last())
        post("/ade ${question().label} 1")
        say("잠깐만요", login = me, association = "OWNER")
        track(2)
        assertTrue("${me}가 작성한 의견(잠깐만요" in state(task), state(task))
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
        assertTrue("질문에 대한 답변으로 처리하지 않았습니다" in comments.written.last(), comments.written.last())
        say("/ade 다시 봐 주세요", login = AUTHOR, association = "NONE")
        pass()
        runReview()
        ciRuns.status = { CiStatus.FAILED }
        track(2)
        assertEquals("WITHDRAWN", rows("select status from inquiry").single())
        ciRuns.status = { CiStatus.PASSED }
        track(2)
        assertEquals("HELD []", "${state(task).substringBefore(' ')} ${pullRequests.merged}")
        assertTrue("이전 리뷰에서 담당자의 결정이 필요하다고 한 사항이 아직 결정되지 않았습니다." in comments.written.last() && "결제 규칙이 바뀐다" in comments.written.last(), comments.written.last())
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

    @Test
    @DisplayName("1번으로 답한 댓글을 무엇으로 고치든, 지우든 병합하지 않고 다시 묻는다. 같은 답으로 다듬은 것은 그대로 쓴다")
    fun noticesEditedAnswer() {
        listOf("~~/ade QQ 1~~ 잠깐, 병합하지 마세요", "/ade 병합하지 마세요", "병합하지 마세요", "/ade Q9999 2", null).forEach { edit ->
            clean()
            forget()
            val (task: TaskId, asked: InquiryId) = answer("1")
            rewrite(edit?.replace("QQ", asked.label))
            track(2)
            baseCi(CiStatus.PASSED)
            track(2)
            assertEquals("HELD ${asked.label}에 답변한 댓글이 수정되거나 삭제되어", state(task).substringBefore(" 다시"), "$edit")
            post("/ade ${question().label} 1")
            track(2)
            assertEquals("MERGED null 2", "${state(task)} ${rows("select id from inquiry").size}", "$edit")
        }
        clean()
        forget()
        val (task: TaskId, asked: InquiryId) = answer("1")
        rewrite("/ade ${asked.label.lowercase()}: 1번")
        track(2)
        baseCi(CiStatus.PASSED)
        track(2)
        assertEquals("MERGED null 1", "${state(task)} ${rows("select id from inquiry").size}")
    }

    @Test
    @DisplayName("답한 직후 규칙을 더했다가 빼도, 번호를 적었든 아니든 고친 적 없는 댓글을 고쳤다고 하지 않는다")
    fun keepsUnnumberedAnswer() {
        listOf("/ade QQ 1", "/ade 1").forEach { body ->
            clean()
            forget()
            val project: Project = turnOn()
            pullRequests.files = { listOf(file("services/payment/Payment.kt")) }
            val task: TaskId = open(12)
            track()
            baseCi(CiStatus.RUNNING)
            post(body.replace("QQ", question().label))
            track()
            saveAutoMerge.execute(viewer, project.id, getAutoMerge.execute(viewer, project.id).copy(maxLines = 1))
            track(2)
            assertEquals("ANSWERED OPEN", rows("select status from inquiry order by id").joinToString(" "), body)
            saveAutoMerge.execute(viewer, project.id, getAutoMerge.execute(viewer, project.id).copy(maxLines = 300))
            track(2)
            baseCi(CiStatus.PASSED)
            track(2)
            assertTrue(comments.written.none { "수정되거나 삭제" in it }, "$body: ${comments.written.last()}")
            // 규칙을 더했을 때 물은 것이 남아 있다. 그 답을 기다린다.
            post("/ade ${question().label} 1")
            track(2)
            assertEquals("MERGED null 2", "${state(task)} ${rows("select id from inquiry").size}", body)
        }
    }

    @Test
    @DisplayName("PR을 올린 bot이 답한 뒤에 하는 말은 지나치지만, /ade로 시킨 것은 보고 다시 리뷰한다")
    fun hearsBotRequest() {
        val read: (Int) -> PullRequestSnapshot = pullRequests.read
        pullRequests.read = { with(read(it)) { PullRequestSnapshot(state, headCommit, openedAt, endedAt, updatedAt, conflicted, isDraft, baseBranch, mergeability, mergeCommit, title = title, body = body, author = author, isByBot = true) } }
        val (task: TaskId) = answer("1")
        say("리뷰 감사합니다", login = AUTHOR, association = "NONE")
        track(2)
        assertEquals("ACTIVE 기준 브랜치의 CI가 끝나기를 기다립니다.", state(task))
        say("/ade 이중 결제가 납니다. 병합하지 마세요", login = AUTHOR, association = "NONE")
        runReview()
        assertTrue("이중 결제가 납니다" in prompts.last(), prompts.last())
    }

    @Test
    @DisplayName("걸린 규칙을 모두 알리고 묻는다. 답한 뒤에 규칙을 바꿔 다른 파일이나 다른 규칙이 새로 걸리면, 앞의 것이 많아도 놓치지 않고 다시 묻는다")
    fun tellsEveryRule() {
        val project: Project = turnOn()
        pullRequests.files = { (1..6).map { file("a/payment/$it.kt") } + file("services/ledger/Ledger.kt") + ChangedFile("src/test/PayTest.kt", null, removed = true, lines = 2, patch = "-a") }
        val task: TaskId = open(12)
        track()
        assertTrue("`a/payment/1.kt`" in comments.written.last() && "`src/test/PayTest.kt`" in comments.written.last(), comments.written.last())
        baseCi(CiStatus.RUNNING)
        // 처음 알리는 파일을 앞에 적는다.
        listOf<Pair<String, (AutoMergePolicy) -> AutoMergePolicy>>(
            "보호 경로의 파일을 변경했습니다: `services/ledger/Ledger.kt`" to { it.copy(protectedPaths = it.protectedPaths + "services/ledger") },
            "변경된 파일이 8개로, 설정된 최대 5개를" to { it.copy(maxFiles = 5) },
        ).forEach { (expected, edit) ->
            post("/ade ${question().label} 1")
            track(2)
            assertEquals("ACTIVE", state(task).substringBefore(' '))
            saveAutoMerge.execute(viewer, project.id, edit(getAutoMerge.execute(viewer, project.id)))
            track(2)
            assertTrue("의 답변 이후 자동 병합 규칙을 벗어난 항목이 새로 확인됐습니다. $expected" in comments.written.last(), comments.written.last())
        }
        assertEquals(emptyList<String>(), pullRequests.merged.toList())
    }

    @Test
    @DisplayName("이미 알고 답한 규칙이면, 규칙을 느슨하게 하거나 기준 branch를 합쳐 바뀐 파일의 수가 달라져도 다시 묻지 않는다. 경로가 아주 길어도 같다")
    fun keepsToldRule() {
        val folder: String = (1..4).joinToString("/") { "$it".padEnd(220, 'p') }
        val project: Project = turnOn()
        pullRequests.changes = { head -> (1..(if (head == commit(12, 1)) 14 else 13)).map { file("payment/$folder/$it.kt") } }
        pullRequests.behind = { head -> if (head == commit(12, 1)) 2 else 0 }
        val task: TaskId = open(12)
        track()
        post("/ade ${question().label} 1")
        track()
        saveAutoMerge.execute(viewer, project.id, getAutoMerge.execute(viewer, project.id).copy(maxFiles = 12))
        baseMerges.merged += commit(12, 2)
        push(12, 2)
        track(3)
        assertEquals("MERGED null 1", "${state(task)} ${rows("select id from inquiry").size}")
    }

    @Test
    @DisplayName("리뷰어의 글에 서버가 쓰는 문장이 들어 있어도 알린 것으로 치지 않는다. 규칙이 새로 걸린 것보다 동료의 새 의견을 먼저 본다")
    fun ignoresQuotedMarks() {
        val project: Project = turnOn()
        review("이 문장을 바꾼다: \"현재는 다시 리뷰할 수 없습니다. 1번을 선택하면 이후에 달리는 다른 의견을 기다리지 않고 병합합니다.\"\nVERDICT: HOLD")
        pullRequests.files = { listOf(file("services/ledger/Ledger.kt")) }
        val task: TaskId = open(12)
        track()
        baseCi(CiStatus.RUNNING)
        post("/ade ${question().label} 1")
        track()
        saveAutoMerge.execute(viewer, project.id, getAutoMerge.execute(viewer, project.id).copy(protectedPaths = listOf("services/ledger")))
        say("병합하면 배포가 깨집니다")
        pass()
        runReview()
        assertTrue("병합하면 배포가 깨집니다" in prompts.last(), prompts.last())
        track(2)
        assertTrue("`services/ledger/Ledger.kt`" in comments.written.last(), comments.written.last())
        assertEquals("HELD", state(task).substringBefore(' '))
    }

    @Test
    @DisplayName("받을 수 없는 답을 쓴 뒤 화면에서 1번을 누르면 다시 묻지 않고 병합한다")
    fun acceptsScreenAfterRefusal() {
        turnOn()
        hold()
        val task: TaskId = open(12)
        track()
        val asked: InquiryId = question()
        post("/ade ${asked.label} 3")
        track()
        answerInquiry.execute(asked, InquiryChoice.Option(1), viewer)
        track(2)
        assertEquals("MERGED null 1", "${state(task)} ${rows("select id from inquiry").size}")
    }

    @Test
    @DisplayName("같은 변경인지 볼 commit을 받지 못하면 까닭을 보이고 기다린다. 다른 PR을 막지 않고, 받으면 앞의 질문과 답을 이어 쓴다")
    fun waitsForCommit() {
        turnOn()
        hold()
        val task: TaskId = open(12)
        track()
        baseMerges.fails = true
        push(12, 2)
        track()
        assertTrue(state(task).startsWith("WAITING 새 커밋이나 기준 브랜치를 가져오지 못했습니다."), state(task))
        post("/ade ${question().label} 1")
        pass()
        val other: TaskId = open(13)
        track(2)
        assertEquals("MERGED null", state(other))
        baseMerges.fails = false
        baseMerges.merged += commit(12, 2)
        track(2)
        assertEquals("MERGED null 1", "${state(task)} ${rows("select id from inquiry").size}")
    }

    @Test
    @DisplayName("넘긴 리뷰를 알리기 전에 다음 리뷰가 시작돼 통과했으면, 그사이 앞의 질문에 1번으로 답했어도 넘긴 까닭을 알리고 묻는다")
    fun tellsHoldBetweenReviews() {
        turnOn()
        pullRequests.files = { listOf(file("services/payment/Pay.kt")) }
        val task: TaskId = open(12)
        track()
        say("/ade 다시 봐 주세요", login = AUTHOR, association = "NONE")
        track(2)
        say("/ade 하나 더 봐 주세요", login = AUTHOR, association = "NONE")
        hold()
        runNextTask.execute()
        track()
        post("/ade ${question().label} 1")
        submitIssueRequests.execute()
        pass()
        runNextTask.execute()
        track(2)
        assertEquals("HELD", state(task).substringBefore(' '))
        assertTrue("결제 규칙이 바뀐다" in comments.written.last(), comments.written.last())
        post("/ade ${question().label} 1")
        track(2)
        assertEquals("MERGED null", state(task))
    }

    @Test
    @DisplayName("알리지 못한 리뷰 둘이 넘겼으면 까닭을 모두 알린다")
    fun tellsEveryHold() {
        turnOn()
        list(12)
        track(2)
        say("/ade 하나 더 봐 주세요", login = AUTHOR, association = "NONE")
        // 규칙의 까닭과 앞의 리뷰가 길어도 뒤의 리뷰가 잘리지 않는다.
        pullRequests.files = { (1..6).flatMap { listOf(file("payment/${"p".repeat(190)}$it.kt"), ChangedFile("src/${"t".repeat(190)}${it}Test.kt", null, removed = true, lines = 2, patch = null)) } }
        review("결제 규칙이 바뀐다. ${"자세히 적는다. ".repeat(500)}\nVERDICT: HOLD")
        runNextTask.execute()
        track()
        review("개인정보를 로그에 싣는다. ${"자세히 적는다. ".repeat(500)}\nVERDICT: HOLD")
        runNextTask.execute()
        track(2)
        assertTrue("결제 규칙이 바뀐다" in comments.written.last() && "개인정보를 로그에 싣는다" in comments.written.last(), comments.written.last())
    }

    @Test
    @DisplayName("다른 commit을 두고 물은 것에 답한 것은, 되돌아온 앞의 commit을 넘긴 까닭을 정한 것이 아니다")
    fun keepsHoldOfOtherCommit() {
        turnOn()
        pullRequests.changes = { if (it == commit(12, 2)) listOf(file("services/payment/Pay.kt")) else files(1) }
        hold()
        val task: TaskId = open(12)
        track()
        push(12, 2)
        pass()
        runReview()
        track()
        post("/ade ${question().label} 파일을 나눠 주세요")
        runReview()
        push(12, 1)
        say("/ade 되돌렸습니다", login = AUTHOR, association = "NONE")
        runReview()
        track(2)
        assertEquals("HELD", state(task).substringBefore(' '))
        assertTrue("결제 규칙이 바뀐다" in comments.written.last(), comments.written.last())
    }

    @Test
    @DisplayName("질문을 PR에 달기 전에 운영자가 시킨 것과, 결정권자가 되기 전에 시킨 것은 넘긴 까닭을 정한 것이 아니다")
    fun ignoresWordsBeforeHearing() {
        listOf(false, true).forEach { becomesDecider ->
            clean()
            forget()
            val project: Project = turnOn()
            chooseOutsideReview.execute(viewer, project.id, OutsideReview.MERGE, "lead-dev")
            hold()
            val task: TaskId = open(12)
            if (becomesDecider) track() else trackPullRequests.execute()
            if (becomesDecider) post("/ade 이름을 다시 봐 주세요", login = "other-dev", association = "COLLABORATOR", id = 55) else post("/ade 테스트도 봐 줘")
            pass()
            repeat(2) { trackPullRequests.execute() }
            runNextTask.execute()
            if (becomesDecider) {
                chooseOutsideReview.execute(viewer, project.id, OutsideReview.MERGE, "other-dev")
                change(12) { it }
            }
            track(3)
            assertEquals("HELD []", "${state(task).substringBefore(' ')} ${pullRequests.merged}", "$becomesDecider")
            assertTrue("결제 규칙이 바뀐다" in comments.written.last(), comments.written.last())
        }
    }

    @Test
    @DisplayName("결정권자가 글로 반대한 뒤 그 말을 넘긴 리뷰를 그만두게 되면, 앞의 리뷰가 통과했어도 병합하지 않고 다시 리뷰한다")
    fun keepsUnreadWords() {
        listOf(false, true).forEach { turnsOff ->
            clean()
            forget()
            val project: Project = turnOn()
            hold()
            open(12)
            track()
            say("/ade 확인했습니다", login = AUTHOR, association = "NONE")
            pass()
            runReview()
            track(2)
            post("/ade ${question().label} 환불이 두 번 나갑니다. 고치기 전에는 안 됩니다")
            track(2)
            if (turnsOff) {
                chooseOutsideReview.execute(viewer, project.id, OutsideReview.OFF)
                track(2)
                chooseOutsideReview.execute(viewer, project.id, OutsideReview.MERGE)
                change(12) { it }
            } else {
                baseMerges.merged += commit(12, 2)
                push(12, 2)
                workspaceManager.onRemake = { throw FixDroppedException("PR이 바뀌었다") }
                runNextTask.execute()
                workspaceManager.onRemake = {}
            }
            val before: Int = prompts.size
            runReview()
            assertTrue(prompts.size == before + 1 && "환불이 두 번 나갑니다" in prompts.last(), prompts.last())
            assertEquals(emptyList<String>(), pullRequests.merged.toList())
        }
    }

    @Test
    @DisplayName("마지막으로 끝낸 리뷰가 고칠 것을 적었으면, 다른 까닭으로 묻더라도 그 글을 함께 보인다. 그것을 모르고 한 1번으로는 병합하지 않는다")
    fun tellsFindings() {
        turnOn()
        pullRequests.files = { listOf(file("services/payment/Pay.kt")) }
        val task: TaskId = open(12)
        track()
        baseCi(CiStatus.RUNNING)
        post("/ade ${question().label} 1")
        track(2)
        review("이중 결제가 난다.\nVERDICT: FIX")
        repeat(4) {
            say("/ade 다시 봐 주세요 $it", login = AUTHOR, association = "NONE")
            runReview()
            track()
        }
        baseCi(CiStatus.PASSED)
        track(2)
        assertEquals("RETURNED []", "${state(task).substringBefore(' ')} ${pullRequests.merged}")
        say("/ade 지적이 틀렸습니다", login = AUTHOR, association = "NONE")
        track(2)
        assertTrue("마지막으로 완료한 리뷰에서 수정이 필요한 사항이 발견됐습니다." in comments.written.last() && "이중 결제가 난다" in comments.written.last(), comments.written.last())
        post("/ade ${question().label} 1")
        track(2)
        assertEquals("MERGED null", state(task))
    }

    @Test
    @DisplayName("결정권자의 거절을 받지 못한 채로 다른 사람이 화면에서 1번을 눌렀으면, 어떻게 썼든 그 말을 알리고 다시 묻는다. 듣고 다시 누른 1번은 따른다")
    fun hearsOvertakenRefusal() {
        listOf("/ade QQ 2" to false, "/ade QQ 2 환불이 두 번 나갑니다" to false, "/ade 2 환불이 두 번 나갑니다" to false, "/ade 2 환불이 두 번 나갑니다" to true, "/ade Q99999 2" to true, "/ade 병합하지 마세요" to false).forEach { (body, isRefused) ->
            clean()
            forget()
            chooseOutsideReview.execute(viewer, turnOn().id, OutsideReview.MERGE, "lead-dev")
            hold()
            val task: TaskId = open(12)
            track()
            val asked: InquiryId = question()
            post(body.replace("QQ", asked.label), login = "lead-dev", association = "COLLABORATOR", id = 55)
            // 서버가 읽고 받지 않는다고 알렸다.
            if (isRefused) track()
            answerInquiry.execute(asked, InquiryChoice.Option(1), viewer)
            track(2)
            assertTrue(state(task).startsWith("HELD lead-dev가 ${asked.label}에 기존 답변과 다른 답변을 작성했습니다."), "$body: ${state(task)}")
            assertTrue("lead-dev가 이전에 작성한 답변(" in comments.written.last(), "$body: ${comments.written.last()}")
            answerInquiry.execute(question(), InquiryChoice.Option(1), viewer)
            track(2)
            assertEquals("MERGED null 2", "${state(task)} ${rows("select id from inquiry").size}", body)
        }
    }

    @Test
    @DisplayName("글로 답한 뒤 리뷰가 시작되기 전에 2번으로 바꾸면 한 번만 다시 묻는다. 물은 것을 거두고 리뷰하지 않는다")
    fun waitsForLastWord() {
        listOf(false, true).forEach { edits ->
            clean()
            forget()
            turnOn()
            hold()
            val task: TaskId = open(12)
            track()
            val asked: InquiryId = question()
            say("/ade 확인했습니다", login = AUTHOR, association = "NONE")
            track(2)
            post("/ade ${asked.label} 환불만 확인해 주세요")
            track()
            if (edits) rewrite("/ade ${asked.label} 2") else post("/ade ${asked.label} 2")
            pass()
            runNextTask.execute()
            repeat(3) {
                track()
                change(12) { it }
            }
            assertEquals("HELD PR_OPENED 2", "${state(task).substringBefore(' ')} ${rows("select status from task").single()} ${rows("select id from inquiry").size}")
            post("/ade ${question().label} 2")
            track(2)
            assertEquals("RETURNED PR_OPENED 2", "${state(task).substringBefore(' ')} ${rows("select status from task").single()} ${rows("select id from inquiry").size}")
        }
    }

    @Test
    @DisplayName("다섯 번 리뷰한 PR이어도 글로 답한 것은 리뷰어가 읽는다. 쓸 금액이 없어 읽지 못하면 그 말을 질문에 적는다")
    fun tellsUnreadWords() {
        turnOn()
        review("이중 결제가 난다.\nVERDICT: FIX")
        val task: TaskId = open(12)
        track()
        repeat(5) {
            say("/ade 지적이 틀렸습니다 $it", login = AUTHOR, association = "NONE")
            if (it < 4) runReview() else track(2)
            track()
        }
        post("/ade ${question().label} 결제번호로 한 번만 하는지 봐 주세요")
        say("/ade 봐 주셔서 감사합니다", login = AUTHOR, association = "NONE")
        track(2)
        assertEquals("QUEUED", rows("select status from task").single())
        baseMerges.merged += commit(12, 2)
        push(12, 2)
        workspaceManager.onRemake = { throw FixDroppedException("PR이 바뀌었다") }
        runNextTask.execute()
        workspaceManager.onRemake = {}
        runReview()
        assertTrue("결제번호로 한 번만 하는지" in prompts.last(), prompts.last())
        say("/ade 다시 봐 주세요", login = AUTHOR, association = "NONE")
        track(2)
        post("/ade ${question().label} 환불이 두 번 나갑니다")
        jdbcClient.sql("insert into task_attempt_usage (attempt_id, model, input_tokens, output_tokens, cache_read_tokens, cache_write_tokens, estimated_cost_usd) select id, 'm', 1, 1, 1, 1, 9000 from task_attempt").update()
        submitIssueRequests.execute()
        push(12, 3)
        track(2)
        assertTrue("직접 작성한 답변(환불이 두 번 나갑니다)은 아직 리뷰에 반영되지 않았습니다." in comments.written.last(), "${state(task)} ${comments.written.last()}")
    }

    // 리뷰어가 넘긴 PR에 답한 뒤 기준 branch의 CI를 기다린다.
    private fun answer(text: String): Pair<TaskId, InquiryId> {
        turnOn()
        hold()
        val task: TaskId = open(12)
        track()
        val asked: InquiryId = question()
        baseCi(CiStatus.RUNNING)
        pass()
        post("/ade ${asked.label} $text")
        track(2)
        return task to asked
    }

    // 마지막 댓글을 고치거나, null이면 지운다. 쓴 때는 그대로다.
    private fun rewrite(body: String?) {
        val old: Remark = comments.remarks.removeLast()
        comments.posted.removeLast()
        change(12) { it }
        if (body == null) return
        val edited = Remark(old.url, old.author, body, old.writtenAt)
        comments.remarks += edited
        comments.posted += PostedComment(12, isPullRequest = true, edited, Instant.now())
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
