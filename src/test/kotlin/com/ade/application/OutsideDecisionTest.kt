package com.ade.application

import com.ade.FakePullRequests
import com.ade.domain.AutoMergePolicy
import com.ade.domain.ChangedFile
import com.ade.domain.CiStatus
import com.ade.domain.InquiryChoice
import com.ade.domain.InquiryId
import com.ade.domain.InquiryWithdrawnException
import com.ade.domain.MergeResult
import com.ade.domain.OutsideReview
import com.ade.domain.Project
import com.ade.domain.ProjectMover
import com.ade.domain.RestorationSettler
import com.ade.domain.TaskId
import com.ade.storage.ProjectRepository
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.springframework.beans.factory.annotation.Autowired

// 밖에서 연 PR을 병합할지 최종 결정권자에게 물은 뒤. 올린 쪽이 답을 넘어서지 못하고, 결정권자가 막힌 채 남지 않는지 본다.
class OutsideDecisionTest(
    @param:Autowired private val projectRepository: ProjectRepository,
    @param:Autowired private val projectMover: ProjectMover,
    @param:Autowired private val restorationSettler: RestorationSettler,
) : OutsidePullRequestAppTest() {
    @Test
    @DisplayName("병합하지 않기로 한 변경은 올린 쪽이나 다른 동료가 다시 시켜도 보지 않는다. 운영자가 시키면 다시 리뷰하고, 통과해도 또 묻는다")
    fun keepsDecline() {
        turnOn()
        hold()
        val task: TaskId = open(12)
        track()
        post("/ade ${question().label} 2 보안 검토가 끝날 때까지")
        track(2)
        assertEquals("RETURNED ${me}가 병합하지 않기로 했습니다. 새 커밋을 push하면 다시 보고, 병합할지 또 묻습니다.", state(task))
        pass()
        post("/ade 지적이 틀렸습니다", login = AUTHOR, association = "NONE", id = 50)
        post("/ade 다시 봐 주세요", login = "colleague", association = "COLLABORATOR", id = 99)
        track(3)
        assertEquals("RETURNED 1", "${state(task).substringBefore(' ')} ${agentRunner.ran.size}")

        post("/ade 다시 봐 주세요")
        runReview()
        assertTrue("보안 검토가 끝날 때까지" in prompts.last().substringBefore("# PR #12"), prompts.last())
        track(2)
        assertTrue("앞에서 ${viewer.login}가 병합하지 않기로 한 PR입니다." in state(task), state(task))
        assertEquals(emptyList<String>(), pullRequests.merged.toList())
    }

    @Test
    @DisplayName("병합하지 않기로 한 뒤 새 commit이 통과해도 또 묻는다. 리뷰어에게 그 답을 알린다")
    fun asksAfterDeclinedPush() {
        turnOn()
        hold()
        val task: TaskId = open(12)
        track()
        answerInquiry.execute(question(), InquiryChoice.Option(2), viewer)
        track(2)
        pass()
        push(12, 2)
        runReview()
        assertTrue("병합하지 않는다" in prompts.last(), prompts.last())
        track(2)
        assertTrue("앞에서 ${viewer.login}가 병합하지 않기로 한 PR입니다." in state(task), state(task))
        assertEquals(emptyList<String>(), pullRequests.merged.toList())
    }

    @Test
    @DisplayName("리뷰어가 사람에게 넘긴 것은 올린 쪽이 다시 시켜 통과해도 사람이 정한다. 그동안 질문은 하나로 두고 결정권자를 거듭 부르지 않는다")
    fun keepsHeldQuestion() {
        turnOn()
        hold()
        val task: TaskId = open(12)
        track()
        val asked: InquiryId = question()
        pass()
        repeat(6) {
            say("/ade 다시 봐 주세요 $it", login = AUTHOR, association = "NONE")
            track(2)
            if (rows("select id from task where status = 'QUEUED'").isNotEmpty()) runNextTask.execute()
            track(2)
        }
        assertEquals("5 []", "${agentRunner.ran.size} ${pullRequests.merged}")
        assertEquals(asked, question())
        assertEquals(1, comments.written.count { "답이 필요하다" in it })
        assertEquals("HELD", state(task).substringBefore(' '))

        // 마지막에 시킨 것은 다시 리뷰할 수 없어 아무도 읽지 않았다. 한 번만 더 묻는다.
        answerInquiry.execute(asked, InquiryChoice.Option(1), viewer)
        track(2)
        assertTrue("새 의견이 또 달렸습니다" in state(task), state(task))
        answerInquiry.execute(question(), InquiryChoice.Option(1), viewer)
        track()
        assertEquals("MERGED null", state(task))
    }

    @Test
    @DisplayName("리뷰하는 동안 병합한다고 답해도 받는다. 그 리뷰에서 고칠 것이 나왔으면 병합하지 않는다")
    fun answersWhileReviewing() {
        turnOn()
        hold()
        val task: TaskId = open(12)
        track()
        say("/ade 다시 봐 주세요", login = AUTHOR, association = "NONE")
        track(2)
        answerInquiry.execute(question(), InquiryChoice.Option(1), viewer)
        review("src/Name.kt:3 비밀번호를 로그에 남긴다.\nVERDICT: FIX")
        runNextTask.execute()
        track(2)
        assertEquals("RETURNED 고칠 것이 있다고 판정했습니다. PR을 올린 쪽이 고쳐 push하면 다시 봅니다.", state(task))
        assertEquals(emptyList<String>(), pullRequests.merged.toList())
    }

    @Test
    @DisplayName("병합한다고 답한 뒤 새 의견이 달려 다시 리뷰해도 통과하면 다시 묻지 않는다")
    fun keepsAnswerThroughReview() {
        turnOn()
        pullRequests.files = { listOf(ChangedFile("services/payment/Pay.kt", null, removed = false, lines = 2, patch = "+a")) }
        val task: TaskId = open(12)
        track()
        post("/ade ${question().label} 1")
        say("감사합니다!", login = AUTHOR)
        runReview()
        track(2)
        assertEquals("MERGED null", state(task))
        assertEquals(1, rows("select id from inquiry").size)
    }

    @Test
    @DisplayName("PR을 다시 보는 사이에 화면에서 답해도 다음에 볼 때 그 답을 따른다")
    fun answersWhileLooking() {
        turnOn()
        val files: List<ChangedFile> = listOf(ChangedFile("services/payment/Pay.kt", null, removed = false, lines = 2, patch = "+a"))
        pullRequests.files = { files }
        val task: TaskId = open(12)
        track()
        val asked: InquiryId = question()
        // 질문을 읽은 뒤, 본 것을 저장하기 전이다.
        pullRequests.files = {
            answerInquiry.execute(asked, InquiryChoice.Option(1), viewer)
            files
        }
        change(12) { it }
        trackPullRequests.execute()
        assertEquals("ANSWERED", rows("select status from inquiry").single())
        pullRequests.files = { files }
        track()
        assertEquals("MERGED null", state(task))
    }

    @Test
    @DisplayName("고칠 것이 있어 돌려보내는 사이에 화면에서 답해도 그 답을 잃지 않는다. 다시 리뷰해 통과하면 또 묻지 않는다")
    fun answersWhileReturning() {
        turnOn()
        hold()
        val task: TaskId = open(12)
        track()
        val asked: InquiryId = question()
        say("/ade 다시 봐 주세요", login = AUTHOR, association = "NONE")
        track(2)
        review("src/Name.kt:3 비밀번호를 로그에 남긴다.\nVERDICT: FIX")
        runNextTask.execute()
        // 질문을 읽은 뒤, 본 것을 저장하기 전이다.
        comments.onRead = { answerInquiry.execute(asked, InquiryChoice.Option(1), viewer) }
        trackPullRequests.execute()
        comments.onRead = {}
        assertEquals("ANSWERED", rows("select status from inquiry").single())
        track(2)
        assertEquals("RETURNED ${asked.value}", rows("select concat_ws(' ', status, inquiry_id) from auto_merge").single())

        pass()
        say("/ade 고칠 것이 아닙니다", login = AUTHOR, association = "NONE")
        runReview()
        track(2)
        assertEquals("MERGED null", state(task))
        assertEquals(1, rows("select id from inquiry").size)
    }

    @Test
    @DisplayName("묻지 않고 병합을 시키면 열려 있던 질문을 거둬, 그사이의 답은 받지 않는다. GitHub가 거절해도 병합하는 중으로 남지 않는다")
    fun answersWhileRefused() {
        val task: TaskId = openWithUnneededQuestion()
        val asked: InquiryId = question()
        pullRequests.merge = {
            assertThrows<InquiryWithdrawnException> { answerInquiry.execute(asked, InquiryChoice.Option(1), viewer) }
            MergeResult.Refused("Base branch was modified")
        }
        trackPullRequests.execute()
        assertEquals("WITHDRAWN", rows("select status from inquiry").single())
        assertEquals("WAITING", state(task).substringBefore(' '))
        pullRequests.merge = { MergeResult.Merged(FakePullRequests.MERGE_COMMIT) }
        track()
        assertEquals("MERGED null", state(task))
    }

    @Test
    @DisplayName("GitHub가 병합을 거절하는 사이에 거둔 질문에 병합하지 말라고 답했으면, 다시 병합을 시키지 않고 묻는다")
    fun asksWhenDeclinedWhileRefused() {
        val task: TaskId = openWithUnneededQuestion()
        val asked: InquiryId = question()
        pullRequests.merge = {
            post("/ade ${asked.label} 2")
            MergeResult.Refused("Base branch was modified")
        }
        trackPullRequests.execute()
        pullRequests.merge = { MergeResult.Merged(FakePullRequests.MERGE_COMMIT) }
        track(3)
        assertEquals("HELD", state(task).substringBefore(' '), state(task))
        assertEquals(listOf("WITHDRAWN", "OPEN"), rows("select status from inquiry order by id"))
        assertEquals(1, pullRequests.merged.size)
    }

    // 묻게 했다가 되돌린다. 이미 알린 것이 있어 질문이 열린 채로 다음에 병합을 시킨다.
    private fun openWithUnneededQuestion(): TaskId {
        val project: Project = turnOn()
        val policy: AutoMergePolicy = getAutoMerge.execute(viewer, project.id)
        val task: TaskId = open(12)
        trackPullRequests.execute()
        sendReplies.execute()
        assertTrue("곧 병합" in state(task), state(task))
        saveAutoMerge.execute(viewer, project.id, policy.copy(protectedPaths = listOf("src")))
        trackPullRequests.execute()
        assertEquals("OPEN", rows("select status from inquiry").single())
        saveAutoMerge.execute(viewer, project.id, policy.copy(version = getAutoMerge.execute(viewer, project.id).version))
        return task
    }

    @Test
    @DisplayName("병합하기 전에 같은 질문에 다른 답을 또 쓰면 마음이 바뀐 것으로 보고 다시 묻는다")
    fun asksAgainWhenMindChanges() {
        turnOn()
        hold()
        val task: TaskId = open(12)
        track()
        val asked: InquiryId = question()
        post("/ade ${asked.label} 1")
        pullRequests.behind = { head -> if (head == commit(12, 1)) 2 else 0 }
        track()
        baseMerges.merged += commit(12, 2)
        ciRuns.status = { CiStatus.RUNNING }
        push(12, 2)
        track(2)
        post("/ade ${asked.label} 잠깐 멈춰 주세요. 배포 중입니다.")
        track()
        ciRuns.status = { CiStatus.PASSED }
        track(2)
        assertEquals("HELD ${me}가 ${asked.label}에 받은 답과 다른 답을 적었습니다. 답은 하나만 받으므로 다시 묻습니다. ${me}가 앞에서 쓴 답(잠깐 멈춰 주세요. 배포 중입니다.)을 받지 못했습니다. 최종 결정권자(`$me`)에게 병합할지 PR에서 물었습니다.", state(task))
        assertEquals(emptyList<String>(), pullRequests.merged.toList())
        post("/ade ${question().label} 1")
        track(2)
        assertEquals("MERGED null", state(task))
    }

    @Test
    @DisplayName("결정권자가 번호 없이 시키거나 없는 번호로 답하면 답하는 법을 알린다. 저장소에 권한이 없으면 까닭을 알린다. 말없이 버리지 않는다")
    fun explainsUnusableAnswer() {
        val project: Project = turnOn()
        chooseOutsideReview.execute(viewer, project.id, OutsideReview.MERGE, "lead-dev")
        hold()
        open(12)
        track()
        val asked: InquiryId = question()
        fun replyTo(body: String, association: String = "COLLABORATOR"): String {
            post(body, login = "lead-dev", association = association, id = 98)
            track()
            return comments.written.last()
        }
        assertTrue("질문의 답으로 받지 않았다. 여기에서 답을 기다리는 질문은 ${asked.label}이다." in replyTo("/ade 병합해 주세요"), comments.written.last())
        assertTrue("그 번호의 질문이 여기에 없다. 여기에서 답을 기다리는 질문은 ${asked.label}이다." in replyTo("/ade Q99999 1"), comments.written.last())
        assertTrue("이 저장소에 권한이 없어 답을 받지 않는다." in replyTo("/ade ${asked.label} 1", association = "CONTRIBUTOR"), comments.written.last())
        assertEquals("OPEN 1", "${rows("select status from inquiry").single()} ${agentRunner.ran.size}")

        // 거둔 질문에 답하면 지금의 질문을 알린다.
        push(12, 2)
        runReview()
        track()
        assertTrue("더는 답이 필요 없다.\n\n여기에서 답을 기다리는 질문은 ${question().label}이다." in replyTo("/ade ${asked.label} 1"), comments.written.last())
        assertEquals(emptyList<String>(), pullRequests.merged.toList())
    }

    @Test
    @DisplayName("글로 답했는데 리뷰를 시작할 수 없으면 번호로 답해 달라고 다시 묻는다. 막힌 채로 두지 않는다")
    fun asksForNumberWhenUnreadable() {
        turnOn()
        pullRequests.files = { listOf(ChangedFile("src/Big.kt", null, removed = false, lines = 9_000, patch = "+x\n".repeat(60_000))) }
        list(12)
        track(2)
        // 묻기 전이나 뒤에 올린 쪽이 시켜도 질문은 그대로다.
        say("/ade 나눌 수 없는 변경입니다", login = AUTHOR)
        track(2)
        val asked: InquiryId = question()
        answerInquiry.execute(asked, InquiryChoice.Option(1, "직접 다 읽어 봤습니다"), viewer)
        track(2)
        assertTrue("${asked.label}의 답을 받았지만 다시 리뷰하지 못했습니다. 지금은 글로 답해도 이어 갈 수 없으니 1번이나 2번으로 답해 주세요." in state(taskOf(12)), state(taskOf(12)))
        answerInquiry.execute(question(), InquiryChoice.Option(1), viewer)
        track()
        assertEquals("MERGED null", state(taskOf(12)))
        assertEquals(0, agentRunner.ran.size)
    }

    @Test
    @DisplayName("규칙을 저장해도 결정권자를 지킨다. 결정권자를 바꾸면 옛 사람의 답은 바로 받지 않는다. 화면에서 다른 사람이 답했으면 그 이름을 적는다")
    fun keepsDecisionMaker() {
        val project: Project = turnOn()
        hold()
        val task: TaskId = open(12)
        track()
        val asked: InquiryId = question()
        chooseOutsideReview.execute(viewer, project.id, OutsideReview.MERGE, "lead_dev")
        post("/ade ${asked.label} 1")
        track(2)
        assertEquals(emptyList<String>(), pullRequests.merged.toList())
        val policy: AutoMergePolicy = getAutoMerge.execute(viewer, project.id)
        saveAutoMerge.execute(viewer, project.id, policy.copy(maxFiles = 7, decisionMaker = null))
        assertEquals("7 lead_dev", getAutoMerge.execute(viewer, project.id).let { "${it.maxFiles} ${it.decisionMaker}" })

        track()
        answerInquiry.execute(question(), InquiryChoice.Option(2), viewer)
        track()
        assertTrue(state(task).startsWith("RETURNED ${me}가 병합하지 않기로 했습니다."), state(task))
    }

    @Test
    @DisplayName("물은 뒤에 까닭이 저절로 사라져도 부른 사람의 답을 기다린다. 규칙을 바꿨으면 다시 보고 병합한다")
    fun waitsForAskedPerson() {
        val project: Project = turnOn()
        pullRequests.files = { listOf(ChangedFile("services/payment/Pay.kt", null, removed = false, lines = 1, patch = "+a")) }
        val task: TaskId = open(12)
        track()
        val asked: InquiryId = question()
        pullRequests.files = { listOf(ChangedFile("src/A.kt", null, removed = false, lines = 1, patch = "+a")) }
        change(12) { it }
        track(2)
        assertEquals("OPEN []", "${rows("select status from inquiry").single()} ${pullRequests.merged}")
        assertEquals(asked, question())

        saveAutoMerge.execute(viewer, project.id, getAutoMerge.execute(viewer, project.id).copy(maxFiles = 20))
        track(2)
        assertEquals("MERGED null", state(task))
        assertEquals("WITHDRAWN", rows("select status from inquiry").single())
    }

    @Test
    @DisplayName("규칙을 바꿔 물은 까닭이 달라졌으면 새로 묻는다. 까닭이 같으면 그대로 둔다")
    fun asksWithNewReason() {
        val project: Project = turnOn()
        pullRequests.files = { listOf("services/payment/Pay.kt", "src/3.kt").map { ChangedFile(it, null, removed = false, lines = 1, patch = "+a") } }
        val task: TaskId = open(12)
        track()
        assertTrue("사람이 보기로 한 파일을 바꿨습니다: `services/payment/Pay.kt`" in comments.written.last(), comments.written.last())
        saveAutoMerge.execute(viewer, project.id, getAutoMerge.execute(viewer, project.id).copy(maxLines = 200))
        track(2)
        assertEquals(1, rows("select id from inquiry").size)

        saveAutoMerge.execute(viewer, project.id, getAutoMerge.execute(viewer, project.id).copy(protectedPaths = listOf("src/3.kt")))
        track(2)
        assertEquals(listOf("WITHDRAWN", "OPEN"), rows("select status from inquiry order by id"))
        assertTrue("사람이 보기로 한 파일을 바꿨습니다: `src/3.kt`" in comments.written.last(), comments.written.last())
        assertTrue("`src/3.kt`" in state(task), state(task))
    }

    @Test
    @DisplayName("프로젝트를 보관하거나 백업에서 되살리면 병합할지 물은 것을 거둔다")
    fun withdrawsWithProject() {
        val project: Project = turnOn()
        hold()
        open(12)
        track()
        projectMover.archive(project.id, checkNotNull(projectRepository.find(project.id)).version, viewer.userId)
        assertEquals("WITHDRAWN", rows("select status from inquiry").single())

        pullRequests.listed = emptyList()
        turnOn()
        open(13)
        track()
        assertEquals("OPEN", rows("select status from inquiry order by id desc limit 1").single())
        jdbcClient.sql("insert into restoration (restored_at) values (utc_timestamp(6))").update()
        try {
            assertTrue(restorationSettler.settle())
        } finally {
            jdbcClient.sql("delete from restoration").update()
        }
        assertFalse(rows("select status from inquiry").contains("OPEN"))
    }
}
