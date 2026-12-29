package com.ade.application

import com.ade.domain.AgentJob
import com.ade.domain.AgentOutcome
import com.ade.domain.AgentResult
import com.ade.domain.ChangedFile
import com.ade.domain.CiStatus
import com.ade.domain.InquiryChoice
import com.ade.domain.InquiryId
import com.ade.domain.OutsideReview
import com.ade.domain.Project
import com.ade.domain.TaskId
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test

// 밖에서 연 PR의 등급과 깊은 리뷰.
class OutsideDeepReviewTest : OutsidePullRequestAppTest() {
    @BeforeEach
    fun changeManyFiles() {
        pullRequests.files = { MANY_FILES }
    }

    @Test
    @DisplayName("큰 PR은 깊은 리뷰까지 통과하면 결정권자에게 묻지 않고 병합한다. 댓글에 등급과 깊은 리뷰를 한 까닭을 적는다")
    fun mergesAfterDeepReview() {
        turnOn()
        val task: TaskId = open(12)
        assertFalse("# 심층 리뷰" in prompts.last(), prompts.last())
        track()
        assertEquals("WAITING $REVIEWER 에이전트가 심층 리뷰를 진행합니다. $TOO_MANY", state(task))
        assertEquals("[] []", "${comments.written} ${pullRequests.merged}")
        review("다시 보아도 맞다.\nGRADE: T1\nVERDICT: MERGE")
        runNextTask.execute()
        assertTrue("# 심층 리뷰" in prompts.last() && TOO_MANY in prompts.last() && "무엇을 바꿨다." in prompts.last(), prompts.last())
        track(3)

        assertEquals("MERGED null", state(task))
        val comment: String = comments.written.first()
        assertTrue("- 등급 T1(설계 변경 없는 수정)" in comment && "- 추가로 진행한 심층 리뷰. 진행한 이유: $TOO_MANY" in comment && "다시 보아도 맞다." in comment, comment)
        assertEquals(0, rows("select id from inquiry").size)
    }

    @Test
    @DisplayName("등급이 높거나 사람이 볼 파일을 바꿨으면 깊은 리뷰 없이 결정권자에게 묻는다. 병합한다고 답하면 그 뒤에 새 의견이 달려 다시 리뷰해도 또 묻지 않고 병합한다")
    fun asksForHighGrades() {
        turnOn()
        review(HIGH)
        val task: TaskId = open(12)
        track(3)
        assertEquals("HELD 등급이 T3(기존 사용 방식 변경)입니다. 이 방향으로 변경할지는 담당자가 결정해야 합니다. 최종 결정권자(`$me`)에게 PR에서 병합 승인을 요청했습니다.", state(task))
        assertTrue(comments.written.single().let { "현재 코드를 병합할까요?" in it && "- 변경 등급: T3(기존 사용 방식 변경)" in it && "프로젝트의 자동 병합 규칙도 충족하지 못했습니다. $TOO_MANY" in it && "기본값이 달라진다." in it }, comments.written.toString())

        post("/ade ${question().label} 1")
        say("감사합니다!", login = AUTHOR)
        runReview()
        track(2)
        assertEquals("MERGED null", state(task))
        assertEquals(listOf("ESCALATED null", "ESCALATED null"), reviews(task))
        assertEquals(1, rows("select id from inquiry").size)

        pullRequests.files = { MANY_FILES.drop(1) + ChangedFile("services/payment/Pay.kt", null, removed = false, lines = 2, patch = "+a") }
        pass()
        val risky: TaskId = open(13)
        track(3)
        assertTrue(state(risky).startsWith("HELD 보호 경로의 파일을 변경했습니다: `services/payment/Pay.kt` $TOO_MANY"), state(risky))
        assertEquals(listOf("APPROVED null"), reviews(risky))
    }

    @Test
    @DisplayName("다른 까닭으로 물은 것에 답하는 동안 끝난 리뷰가 높은 등급을 매기면 그 등급으로 다시 묻는다. 물을 때 알린 등급보다 높아져도 그렇다")
    fun asksForNewGrade() {
        pullRequests.files = { listOf(ChangedFile("services/payment/Pay.kt", null, removed = false, lines = 2, patch = "+a")) }
        turnOn()
        val task: TaskId = open(12)
        track()
        listOf("T3(기존 사용 방식 변경)", "T4(새로운 개념 도입)").forEach { grade ->
            say("/ade 다시 봐 주세요", login = AUTHOR, association = "NONE")
            track(2)
            post("/ade ${question().label} 1")
            track()
            review("달라진다.\nGRADE: ${grade.take(2)}\nVERDICT: MERGE")
            runNextTask.execute()
            track(2)
            assertEquals("HELD []", "${state(task).substringBefore(' ')} ${pullRequests.merged}")
            assertTrue("등급이 ${grade}입니다." in comments.written.last(), comments.written.last())
        }
        post("/ade ${question().label} 1")
        track(2)
        assertEquals("MERGED null", state(task))
    }

    @Test
    @DisplayName("리뷰 둘 사이에 나온 높은 등급을 알리지 못했으면, 마지막 리뷰의 등급이 낮고 앞의 질문에 1번으로 답했어도 알리고 묻는다")
    fun tellsGradeBetweenReviews() {
        pullRequests.files = { MANY_FILES.take(1) }
        turnOn()
        review(HIGH)
        val task: TaskId = open(12)
        track()
        say("/ade 다시 봐 주세요", login = AUTHOR, association = "NONE")
        track(2)
        say("/ade 하나 더 봐 주세요", login = AUTHOR, association = "NONE")
        review("새 구조가 생긴다.\nGRADE: T4\nVERDICT: MERGE")
        runNextTask.execute()
        track()
        post("/ade ${question().label} 1")
        submitIssueRequests.execute()
        pass()
        runNextTask.execute()
        track(2)
        assertTrue(state(task).startsWith("HELD 이전 리뷰 결과입니다. 등급이 T4(새로운 개념 도입)입니다."), state(task))
        assertTrue("새 구조가 생긴다." in comments.written.last(), comments.written.last())
        post("/ade ${question().label} 1")
        track(2)
        assertEquals("MERGED null", state(task))
    }

    @Test
    @DisplayName("등급을 알고 병합한다고 답했으면, 그 뒤에 고칠 것이나 다른 까닭으로 넘긴 것이 끼어도 같은 등급으로 또 묻지 않는다")
    fun keepsAnswerAcrossVerdicts() {
        listOf("1. 이름이 틀리다.\nGRADE: T3\nVERDICT: FIX" to 1, "결제 규칙이 바뀐다.\nVERDICT: HOLD" to 2).forEach { (report, questions) ->
            clean()
            forget()
            pullRequests.files = { MANY_FILES.take(1) }
            turnOn()
            review(HIGH)
            val task: TaskId = open(12)
            track()
            post("/ade ${question().label} 1")
            say("감사합니다!", login = AUTHOR)
            review(report)
            runReview()
            track()
            if (questions == 2) post("/ade ${question().label} 1")
            say("/ade 이름은 규칙대로입니다", login = AUTHOR, association = "NONE")
            review(HIGH)
            runReview()
            track(2)
            assertEquals("MERGED null $questions", "${state(task)} ${rows("select id from inquiry").size}")
        }
    }

    @Test
    @DisplayName("병합한다고 답한 결정권자가 다시 보라고 시켰으면, 그 뒤에 나온 같은 등급을 앞의 답으로 정한 것으로 치지 않는다")
    fun withdrawsAnswerWhenDeciderAsksAgain() {
        pullRequests.files = { MANY_FILES.take(1) }
        turnOn()
        review(HIGH)
        val task: TaskId = open(12)
        track()
        ciRuns.status = { CiStatus.RUNNING }
        change(12) { it }
        track()
        post("/ade ${question().label} 1")
        track()
        post("/ade 잠깐, 기본값을 꼭 바꿔야 하는지 다시 봐 줘")
        ciRuns.status = { CiStatus.PASSED }
        change(12) { it }
        track(2)
        say("/ade 까닭을 본문에 적었습니다", login = AUTHOR, association = "NONE")
        review("여전히 기본값이 바뀐다.\nGRADE: T3\nVERDICT: MERGE")
        runNextTask.execute()
        track()
        pass()
        runNextTask.execute()
        track(2)
        assertTrue(state(task).startsWith("HELD ${me}가 작성한 의견(잠깐, 기본값을") && "이전 리뷰 결과입니다. 등급이 T3" in state(task), state(task))
        assertTrue("여전히 기본값이 바뀐다." in comments.written.last(), comments.written.last())
        // 답하지 않았으면 CI를 다시 돌려도 병합하지 않는다.
        listOf(CiStatus.FAILED, CiStatus.PASSED).forEach { status ->
            ciRuns.status = { status }
            change(12) { it }
            track(2)
        }
        assertEquals("HELD []", "${state(task).substringBefore(' ')} ${pullRequests.merged}")
        post("/ade ${question().label} 1")
        track(2)
        assertEquals("MERGED null", state(task))
    }

    @Test
    @DisplayName("거둔 답과, 리뷰하는 동안 쓴 다른 말로는 그 리뷰가 매긴 높은 등급을 정한 것으로 치지 않는다")
    fun ignoresRemarkDuringReview() {
        pullRequests.files = { MANY_FILES.take(1) }
        turnOn()
        review(HIGH)
        val task: TaskId = open(12)
        track()
        ciRuns.status = { CiStatus.RUNNING }
        change(12) { it }
        track()
        post("/ade ${question().label} 1")
        track()
        post("/ade 잠깐, 기본값을 꼭 바꿔야 하는지 다시 봐 줘")
        ciRuns.status = { CiStatus.PASSED }
        change(12) { it }
        track(2)
        post("/ade 그리고 함수 이름도 봐 줘")
        review(HIGH)
        runNextTask.execute()
        track()
        pass()
        runNextTask.execute()
        track(2)
        assertTrue(state(task).startsWith("HELD ${me}가 작성한 의견(잠깐, 기본값을") && "이전 리뷰 결과입니다. 등급이 T3" in state(task), state(task))
    }

    @Test
    @DisplayName("등급을 물은 질문을 거둔 뒤에 운영자가 다른 판정을 두고 시킨 것은 그 등급을 정한 것이 아니다")
    fun keepsGradeOfWithdrawnQuestion() {
        pullRequests.files = { MANY_FILES.take(1) }
        chooseOutsideReview.execute(viewer, turnOn().id, OutsideReview.MERGE, "lead-dev")
        review(HIGH)
        val task: TaskId = open(12)
        track()
        say("/ade 다시 봐 주세요", login = AUTHOR, association = "NONE")
        review("1. 이름이 틀리다.\nGRADE: T1\nVERDICT: FIX")
        runReview()
        track()
        post("/ade 이름은 이대로 둔다")
        pass()
        runReview()
        track(2)
        assertTrue(state(task).startsWith("HELD 이전 리뷰 결과입니다. 등급이 T3"), state(task))
    }

    @Test
    @DisplayName("등급을 빠뜨린 통과는 그 뒤의 리뷰를 끝내지 못했어도 결정권자가 읽어야 병합한다")
    fun keepsUngradedAfterFailure() {
        pullRequests.files = { listOf(ChangedFile("services/payment/Pay.kt", null, removed = false, lines = 2, patch = "+a")) }
        turnOn()
        val task: TaskId = open(12)
        track()
        say("/ade 다시 봐 주세요", login = AUTHOR, association = "NONE")
        review("기본값이 바뀐다.\nVERDICT: MERGE")
        runReview()
        track()
        jdbcClient.sql("update task_fix set finished_at = finished_at - interval 6 minute").update()
        track()
        post("/ade ${question().label} 1")
        agentRunner.behavior = { AgentResult(AgentOutcome.FAILED, failureReason = "모델이 답하지 않았다") }
        runNextTask.execute()
        track(2)
        assertTrue(state(task).startsWith("HELD 리뷰를 완료하지 못했습니다."), state(task))
        assertTrue("기본값이 바뀐다." in comments.written.last(), comments.written.last())
        post("/ade ${question().label} 1")
        track(2)
        assertEquals("MERGED null", state(task))
    }

    @Test
    @DisplayName("더 높은 등급을 알리는 질문에 글로 반대했으면, 그 뒤에 나온 낮은 등급도 앞의 답으로 정한 것으로 치지 않는다")
    fun withdrawsAnswerWhenDeciderObjects() {
        pullRequests.files = { MANY_FILES.take(1) }
        turnOn()
        review(HIGH)
        val task: TaskId = open(12)
        track()
        post("/ade ${question().label} 1")
        say("감사합니다!", login = AUTHOR)
        review("새 구조가 생긴다.\nGRADE: T4\nVERDICT: MERGE")
        runReview()
        track(2)
        post("/ade ${question().label} 새 기본값도 원하지 않는다. 예전 방식이 남는지 봐 줘")
        track(2)
        say("/ade 예전 방식은 설정으로 남습니다", login = AUTHOR, association = "NONE")
        review(HIGH)
        runNextTask.execute()
        track()
        pass()
        runNextTask.execute()
        track(2)
        assertTrue(state(task).startsWith("HELD 이전 리뷰 결과입니다. 등급이 T3"), state(task))
    }

    @Test
    @DisplayName("고칠 것과 함께 매긴 높은 등급은, 운영자가 다른 말로 다시 시켜 낮은 등급이 나와도 알리고 묻는다")
    fun asksForGradeReturnedWithFindings() {
        pullRequests.files = { MANY_FILES.take(1) }
        turnOn()
        review("1. 이름이 틀리다.\nGRADE: T3\nVERDICT: FIX")
        val task: TaskId = open(12)
        track()
        post("/ade 이름은 이대로 둔다")
        pass()
        runReview()
        track(2)
        assertTrue(state(task).startsWith("HELD 이전 리뷰 결과입니다. 등급이 T3"), state(task))
        assertTrue("- 판정: 수정 필요\n- 변경 등급: T3(기존 사용 방식 변경)" in comments.written.last(), comments.written.last())
        post("/ade ${question().label} 1")
        track(2)
        assertEquals("MERGED null", state(task))
    }

    @Test
    @DisplayName("등급이 높은 commit으로 되돌렸으면, 그 뒤의 commit에서 나온 지적이 남아 있을 수 있어 다시 리뷰한다")
    fun reviewsRevertedHighGrade() {
        pullRequests.files = { MANY_FILES.take(1) }
        turnOn()
        review(HIGH)
        val task: TaskId = open(12)
        track()
        push(12, 2)
        review("1. 비밀번호를 로그에 남긴다.\nGRADE: T2\nVERDICT: FIX")
        runReview()
        track()
        push(12, 1)
        review(HIGH)
        runReview()
        assertTrue("비밀번호를 로그에 남긴다." in prompts.last(), prompts.last())
        track(2)
        assertTrue(state(task).startsWith("HELD 등급이 T3"), state(task))
    }

    @Test
    @DisplayName("다른 까닭으로 물은 것에 답하는 동안 끝난 리뷰가 등급을 빠뜨렸으면 바로 병합하지 않고 한 번 더 리뷰한다")
    fun repeatsUngradedWhileAnswering() {
        pullRequests.files = { listOf(ChangedFile("services/payment/Pay.kt", null, removed = false, lines = 2, patch = "+a")) }
        turnOn()
        val task: TaskId = open(12)
        track()
        say("/ade 다시 봐 주세요", login = AUTHOR, association = "NONE")
        track(2)
        post("/ade ${question().label} 1")
        track()
        review("기본값이 바뀐다.\nVERDICT: MERGE")
        runNextTask.execute()
        track()
        assertEquals("WAITING 리뷰를 완료하지 못했습니다. 잠시 뒤 다시 시도합니다.", state(task))
        listOf("task_fix set finished_at = finished_at", "inquiry set asked_at = asked_at").forEach { jdbcClient.sql("update $it - interval 6 minute").update() }
        review(HIGH)
        runReview()
        track(2)
        assertTrue(state(task).startsWith("HELD 등급이 T3"), state(task))
    }

    @Test
    @DisplayName("등급을 알고 병합한다고 답한 PR은 그 뒤의 리뷰가 낮은 등급을 매겨도 또 묻지 않는다")
    fun keepsAnswerForLowerGrade() {
        pullRequests.files = { MANY_FILES.take(1) }
        turnOn()
        review(HIGH)
        val task: TaskId = open(12)
        track()
        post("/ade ${question().label} 1")
        say("감사합니다!", login = AUTHOR)
        track(2)
        say("저도 확인했습니다")
        runNextTask.execute()
        pass()
        runReview()
        track(2)
        assertEquals("MERGED null", state(task))
        assertEquals("3 1", "${reviews(task).size} ${rows("select id from inquiry").size}")
    }

    @Test
    @DisplayName("등급이 높아 물은 PR은 올린 쪽이 다시 시켜 낮은 등급이 나와도 사람이 정한다. 새 commit의 리뷰어에게는 앞의 등급을 알린다")
    fun keepsHighGrade() {
        pullRequests.files = { MANY_FILES.take(1) }
        turnOn()
        review(HIGH)
        val task: TaskId = open(12)
        track()
        val asked: InquiryId = question()
        pass()
        say("/ade 다시 봐 주세요", login = AUTHOR, association = "NONE")
        runReview()
        assertTrue("# 앞의 리뷰가 매긴 높은 등급" in prompts.last() && "기본값이 달라진다." in prompts.last(), prompts.last())
        track(2)
        assertTrue(state(task).startsWith("HELD 이전 리뷰 결과입니다. 등급이 T3"), state(task))
        assertEquals("$asked []", "${question()} ${pullRequests.merged}")

        push(12, 2)
        runReview()
        assertTrue("# 앞의 리뷰가 매긴 높은 등급" in prompts.last(), prompts.last())
    }

    @Test
    @DisplayName("고칠 것과 함께 높은 등급을 매긴 PR을 올린 쪽이 고치지 않고 다시 시켜 통과해도 사람이 정한다")
    fun keepsGradeOfReturned() {
        pullRequests.files = { MANY_FILES.take(1) }
        turnOn()
        review("1. 이름이 틀리다.\nGRADE: T3\nVERDICT: FIX")
        val task: TaskId = open(12)
        track()
        assertEquals("RETURNED", state(task).substringBefore(' '))
        pass()
        say("/ade 이름은 맞습니다", login = AUTHOR, association = "NONE")
        runReview()
        track(2)
        assertTrue(state(task).startsWith("HELD 이전 리뷰 결과입니다. 등급이 T3"), state(task))
        assertEquals(emptyList<String>(), pullRequests.merged.toList())
    }

    @Test
    @DisplayName("등급 때문에 물은 것에 글로 답하면 그 말을 넘겨 다시 리뷰한다. 정한 것을 빼고 매긴 등급이 낮으면 병합하고, 그래도 높으면 또 묻는다")
    fun reviewsAfterWrittenAnswer() {
        pullRequests.files = { MANY_FILES.take(1) }
        turnOn()
        review(HIGH)
        val task: TaskId = open(12)
        track()
        answerInquiry.execute(question(), InquiryChoice.Option(1, "기본값은 바꾸기로 했다"), viewer)
        runReview()
        track(2)
        assertTrue(state(task).startsWith("HELD 등급이 T3"), state(task))
        assertEquals(2, rows("select id from inquiry").size)

        answerInquiry.execute(question(), InquiryChoice.Option(1, "기본값은 이미 정했다"), viewer)
        pass()
        runReview()
        assertTrue("기본값은 이미 정했다" in prompts.last(), prompts.last())
        track(2)
        assertEquals("MERGED null", state(task))
    }

    @Test
    @DisplayName("올린 쪽이 다시 시켜 같은 높은 등급이 또 나와도 결정권자를 다시 부르지 않는다. 그 질문에 답하면 두 리뷰의 등급을 모두 정한 것이다")
    fun asksOnceForSameGrade() {
        pullRequests.files = { MANY_FILES.take(1) }
        val project: Project = turnOn()
        review(HIGH)
        val task: TaskId = open(12)
        track()
        val asked: InquiryId = question()
        say("/ade 다시 봐 주세요", login = AUTHOR, association = "NONE")
        runReview()
        track(2)
        assertEquals(asked, question())
        // 까닭이 그대로면 규칙을 다시 저장해도 새로 묻지 않는다.
        pass()
        say("/ade 또 봐 주세요", login = AUTHOR, association = "NONE")
        runReview()
        saveAutoMerge.execute(viewer, project.id, getAutoMerge.execute(viewer, project.id))
        track(2)
        assertEquals(asked, question())

        answerInquiry.execute(asked, InquiryChoice.Option(1, "기본값은 바꾸기로 했다"), viewer)
        pass()
        runReview()
        track(2)
        assertEquals("MERGED null", state(task))
    }

    @Test
    @DisplayName("깊은 리뷰가 등급을 두 번 빠뜨리면 그 리뷰가 쓴 글을 보이고 묻는다")
    fun showsUngradedDeepReview() {
        turnOn()
        val task: TaskId = open(12)
        track()
        review("깊이 보니 기본값이 바뀐다.\nVERDICT: MERGE")
        runNextTask.execute()
        track()
        jdbcClient.sql("update task_fix set finished_at = finished_at - interval 6 minute").update()
        runReview()
        track(2)
        assertTrue(state(task).startsWith("HELD 심층 리뷰를 완료하지 못했습니다. $TOO_MANY"), state(task))
        assertTrue("깊이 보니 기본값이 바뀐다." in comments.written.single(), comments.written.toString())
    }

    @Test
    @DisplayName("깊은 리뷰가 넘기거나 끝나지 않으면 병합하지 않고 결정권자에게 묻는다. 끝나지 않은 것은 첫 리뷰를 되풀이하지 않고 한 번 더 한다")
    fun asksWhenDeepReviewFails() {
        turnOn()
        val held: TaskId = open(12)
        track()
        hold()
        runNextTask.execute()
        track(3)
        assertTrue(state(held).startsWith("HELD 리뷰에서 담당자의 결정이 필요한 사항이 발견됐습니다."), state(held))

        pass()
        val unfinished: TaskId = open(13)
        track()
        agentRunner.behavior = { job: AgentJob ->
            prompts += job.prompt
            AgentResult(AgentOutcome.FAILED, failureReason = "모델이 답하지 않았다")
        }
        runNextTask.execute()
        track()
        assertEquals("WAITING 리뷰를 완료하지 못했습니다. 잠시 뒤 다시 시도합니다.", state(unfinished))
        jdbcClient.sql("update task_fix set finished_at = finished_at - interval 6 minute").update()
        runReview()
        assertTrue("# 심층 리뷰" in prompts.last(), prompts.last())
        track(3)
        assertTrue(state(unfinished).startsWith("HELD 심층 리뷰를 완료하지 못했습니다. $TOO_MANY"), state(unfinished))
        assertEquals(listOf("APPROVED null", "HELD $TOO_MANY", "HELD $TOO_MANY"), reviews(unfinished))
        assertEquals(emptyList<String>(), pullRequests.merged.toList())
    }

    @Test
    @DisplayName("깊은 리뷰에서 넘긴 것은 규칙을 올려 크기에 걸리지 않게 되어도 첫 리뷰만으로 병합하지 않는다")
    fun keepsDeepReview() {
        val project: Project = turnOn()
        val task: TaskId = open(12)
        track()
        review(HIGH)
        runNextTask.execute()
        track(2)
        saveAutoMerge.execute(viewer, project.id, getAutoMerge.execute(viewer, project.id).copy(maxFiles = 50))
        track(3)
        assertTrue(state(task).startsWith("HELD 등급이 T3"), state(task))
        assertEquals(emptyList<String>(), pullRequests.merged.toList())
    }

    @Test
    @DisplayName("판정만 하는 프로젝트에서도 큰 PR은 깊은 리뷰를 한 뒤 한 번만 알린다. 병합하지 않고, 등급이 높으면 직접 볼 것으로 적는다")
    fun reportsAfterDeepReview() {
        turnOn(OutsideReview.REVIEW)
        val task: TaskId = open(12)
        track()
        assertEquals(0, comments.written.size)
        runNextTask.execute()
        track(3)
        assertEquals("HELD 병합 가능하다고 판정했습니다. 병합은 직접 진행해야 합니다.", state(task))
        assertTrue(comments.written.single().let { "- 변경 등급: T2(소규모 기능 추가)" in it && "심층 리뷰를 진행한 이유" in it && "직접 확인해야 할 사항이 있습니다" !in it }, comments.written.toString())

        review(HIGH)
        open(13)
        track(3)
        assertTrue(comments.written.last().let { "병합하기 전에 직접 확인해야 할 사항이 있습니다. 등급이 T3(기존 사용 방식 변경)입니다." in it && TOO_MANY in it }, comments.written.toString())
        assertEquals("3 []", "${agentRunner.ran.size} ${pullRequests.merged}")
    }

    @Test
    @DisplayName("판정만 하는 프로젝트에서 올린 쪽이 다시 시켜 통과하면, 앞에서 넘긴 것과 높은 등급을 직접 볼 것으로 적는다")
    fun reportsEarlierHold() {
        pullRequests.files = { MANY_FILES.take(1) }
        turnOn(OutsideReview.REVIEW)
        listOf("결제 규칙이 바뀐다.\nVERDICT: HOLD" to "이전 리뷰에서 담당자의 결정이 필요하다고 한 사항이 아직 결정되지 않았습니다.", HIGH to "이전 리뷰 결과입니다. 등급이 T3(기존 사용 방식 변경)입니다.").forEachIndexed { index, (report, told) ->
            review(report)
            if (index == 0) open(12) else push(12, 2).also { runReview() }
            track()
            pass()
            say("/ade 다시 봐 주세요", login = AUTHOR, association = "NONE")
            runReview()
            track(2)
            assertTrue(comments.written.last().let { "**판정: 병합 가능.**" in it && "병합하기 전에 직접 확인해야 할 사항이 있습니다. $told" in it }, comments.written.last())
        }
    }

    // 리뷰의 결과와 깊은 리뷰를 한 까닭.
    private fun reviews(id: TaskId): List<String> = rows("select concat(coalesce(result, '-'), ' ', coalesce(deep_for, 'null')) from task_fix where task_id = '${id.value}' order by fix_number")

    companion object {
        private const val HIGH = "기본값이 달라진다.\nGRADE: T3\nVERDICT: MERGE"

        // 파일 10개까지인 기본 규칙을 넘는다.
        private val MANY_FILES: List<ChangedFile> = List(11) { ChangedFile("src/Name$it.kt", null, removed = false, lines = 2, patch = "+a") }
        private const val TOO_MANY = "변경된 파일이 11개로, 설정된 최대 10개를 초과합니다."
    }
}
