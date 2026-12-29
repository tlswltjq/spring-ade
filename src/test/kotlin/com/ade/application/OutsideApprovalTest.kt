package com.ade.application

import com.ade.FakePullRequests
import com.ade.domain.CiStatus
import com.ade.domain.InquiryId
import com.ade.domain.Mergeability
import com.ade.domain.OutsideReview
import com.ade.domain.Project
import com.ade.domain.PullRequestSnapshot
import com.ade.domain.PullRequestState
import com.ade.domain.Remark
import com.ade.domain.ReviewState
import com.ade.domain.TaskId
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test

// 밖에서 연 PR을 병합할지 GitHub의 리뷰로 답하는 일. Approve는 병합, Request changes는 병합하지 않는 것이다.
class OutsideApprovalTest : OutsidePullRequestAppTest() {
    @Test
    @DisplayName("승인을 기다리는 PR에 최종 결정권자가 Approve하면 병합하고 병합 승인자로 적는다. 방법은 묻는 댓글에 있다")
    fun mergesByApproval() {
        turnOn()
        hold()
        val task: TaskId = open(12)
        track()
        val asked: InquiryId = question()
        assertTrue(comments.written.any { "Approve 리뷰를" in it && "Request changes 리뷰를" in it }, comments.written.toString())

        val review: Remark = submit(ReviewState.APPROVED)
        track(2)

        assertEquals(listOf("12 ${commit(12, 1)}"), pullRequests.merged)
        assertEquals("MERGED ${asked.value}", rows("select concat(status, ' ', inquiry_id) from auto_merge").single())
        assertEquals("ANSWERED 1 $me ${review.url}", rows("select concat(status, ' ', answered_option, ' ', answered_by, ' ', answer_url) from inquiry").single())
        assertEquals(1, agentRunner.ran.size)
        assertTrue(rows("select body from reply").none { "병합 승인으로 처리했습니다" in it })
        merged(12)
        assertEquals("MERGED", rows("select status from auto_merge where task_id = '${task.value}'").single())
    }

    @Test
    @DisplayName("등급처럼 PR만 보고 정할 수 있는 것은 묻기 전에 한 Approve도 승인으로 받는다. 묻지 않고, 무엇을 승인으로 처리했는지 알린다")
    fun acceptsEarlyApproval() {
        turnOn()
        review("쓰던 방식을 바꾼다.\nGRADE: T3\nVERDICT: MERGE")
        list(12)
        track(2)
        submit(ReviewState.APPROVED)
        runReview()
        track(2)

        assertEquals(listOf("12 ${commit(12, 1)}"), pullRequests.merged)
        assertEquals(1, comments.written.count { "병합 승인으로 처리했습니다" in it && "T3" in it }, comments.written.toString())
        assertTrue(comments.written.none { "답변이 필요합니다" in it }, comments.written.toString())
        assertEquals("ANSWERED $me", rows("select concat(status, ' ', answered_by) from inquiry").single())
    }

    @Test
    @DisplayName("리뷰어가 적은 문제를 보기 전에 한 Approve로는 병합하지 않고 묻는다. 물은 뒤에 다시 Approve하면 병합한다")
    fun asksWhenProblemIsUnread() {
        turnOn()
        hold()
        list(12)
        track(2)
        submit(ReviewState.APPROVED)
        runReview()
        track(2)
        assertEquals(emptyList<String>(), pullRequests.merged.toList())
        question()

        submit(ReviewState.APPROVED)
        track(2)
        assertEquals(listOf("12 ${commit(12, 1)}"), pullRequests.merged)
    }

    @Test
    @DisplayName("Approve한 뒤 새 commit으로 내용이 달라지면 다시 리뷰하고 다시 묻는다. 앞의 Approve를 쓰지 않은 이유를 알린다")
    fun asksAgainAfterPush() {
        turnOn()
        hold()
        val task: TaskId = open(12)
        track()
        submit(ReviewState.APPROVED)
        push(12, 2)
        runReview()
        track(2)

        assertEquals(emptyList<String>(), pullRequests.merged.toList())
        assertTrue(rows("select background from inquiry where id = ${question().value}").single().contains("이전 커밋(${commit(12, 1).take(7)})"), rows("select background from inquiry").toString())

        submit(ReviewState.APPROVED)
        track(2)
        assertEquals(listOf("12 ${commit(12, 2)}"), pullRequests.merged)
        assertTrue(state(task).startsWith("MERGED"), state(task))
    }

    @Test
    @DisplayName("Approve한 뒤 기준 branch만 합친 commit이면 다시 묻지 않고 병합한다")
    fun keepsApprovalAfterBaseMerge() {
        turnOn()
        hold()
        open(12)
        track()
        ciRuns.status = { CiStatus.RUNNING }
        submit(ReviewState.APPROVED)
        track(2)
        assertEquals(emptyList<String>(), pullRequests.merged.toList())
        baseMerges.merged += commit(12, 2)
        push(12, 2)
        ciRuns.status = { CiStatus.PASSED }
        track(3)

        assertEquals(listOf("12 ${commit(12, 2)}"), pullRequests.merged)
        assertEquals(1, agentRunner.ran.size)
    }

    @Test
    @DisplayName("Request changes는 병합하지 않는다는 답이다. 올린 쪽이 새 commit을 push하면 다시 리뷰하고 묻는다. 같은 commit에 다시 Approve하면 병합한다")
    fun rejectsByReview() {
        turnOn()
        hold()
        val task: TaskId = open(12)
        track()
        submit(ReviewState.CHANGES_REQUESTED, "이름을 줄여 주세요")
        track(3)
        assertEquals("RETURNED ${me}가 병합하지 않기로 결정했습니다. 새 커밋을 push하면 다시 리뷰하고 병합 여부를 새로 확인합니다.", state(task))
        assertEquals("ANSWERED 2 $me", rows("select concat(status, ' ', answered_option, ' ', answered_by) from inquiry").single())

        submit(ReviewState.APPROVED)
        track(3)
        assertEquals(listOf("12 ${commit(12, 1)}"), pullRequests.merged)
        assertEquals(1, agentRunner.ran.size)
    }

    @Test
    @DisplayName("묻기 전에 Request changes를 남겨도 병합하지 않는다. 새 commit을 리뷰어가 통과시켜도 자동 병합하지 않고 묻는다")
    fun rejectsBeforeAsking() {
        turnOn()
        list(12)
        track(2)
        submit(ReviewState.CHANGES_REQUESTED, "이름을 줄여 주세요")
        track(2)
        if (rows("select id from task where status = 'QUEUED'").isNotEmpty()) runNextTask.execute()
        track(3)
        val task: TaskId = taskOf(12)
        assertTrue(state(task).startsWith("RETURNED ${me}가 변경을 요청했습니다(Request changes)."), state(task))
        assertEquals("ANSWERED 2 $me", rows("select concat(status, ' ', answered_option, ' ', answered_by) from inquiry").single())
        assertTrue(comments.written.none { "답변이 필요합니다" in it }, comments.written.toString())

        push(12, 2)
        runReview()
        track(2)
        assertEquals(emptyList<String>(), pullRequests.merged.toList())
        assertTrue("병합하지 않기로" in rows("select background from inquiry where id = ${question().value}").single(), rows("select background from inquiry").toString())
        submit(ReviewState.APPROVED)
        track(2)
        assertEquals(listOf("12 ${commit(12, 2)}"), pullRequests.merged)
    }

    @Test
    @DisplayName("묻기 전에 남긴 Request changes는 최종 결정권자를 바꿔도 남는다. 새 결정권자가 정할 때까지 자동 병합하지 않는다")
    fun keepsRejectionAfterDeciderChanged() {
        val project: Project = turnOn()
        chooseOutsideReview.execute(viewer, project.id, OutsideReview.MERGE, "lead-dev")
        list(12)
        track(2)
        submit(ReviewState.CHANGES_REQUESTED, "이 방식은 안 됩니다", login = "lead-dev", association = "COLLABORATOR", id = 55)
        track(2)
        if (rows("select id from task where status = 'QUEUED'").isNotEmpty()) runNextTask.execute()
        track(2)
        assertTrue(state(taskOf(12)).startsWith("RETURNED lead-dev가 변경을 요청했습니다"), state(taskOf(12)))
        chooseOutsideReview.execute(viewer, project.id, OutsideReview.MERGE, "")
        track(3)
        if (rows("select id from task where status = 'QUEUED'").isNotEmpty()) runNextTask.execute()
        track(3)
        assertEquals(emptyList<String>(), pullRequests.merged.toList())
    }

    @Test
    @DisplayName("묻기 전에 Approve한 뒤 멈추라고 했으면 병합하지 않고 묻는다")
    fun readsWordsAfterEarlyApproval() {
        turnOn()
        review("쓰던 방식을 바꾼다.\nGRADE: T3\nVERDICT: MERGE")
        list(12)
        track(2)
        submit(ReviewState.APPROVED)
        post("잠깐, 아직 병합하지 마세요. 확인할 것이 남았어요")
        runReview()
        track(3)
        assertEquals(emptyList<String>(), pullRequests.merged.toList())
        question()

        submit(ReviewState.APPROVED)
        track(2)
        assertEquals(listOf("12 ${commit(12, 1)}"), pullRequests.merged)
    }

    @Test
    @DisplayName("승인으로 받지 않은 Approve는 이유를 적어 알린다. 이전 commit에 했거나, 리뷰어가 고칠 것을 알리기 전에 했을 때다. 같은 것을 되풀이해 알리지 않는다")
    fun tellsUnusedApproval() {
        turnOn()
        hold()
        open(12)
        track()
        push(12, 2)
        runReview()
        track(2)
        val asked: InquiryId = question()
        submit(ReviewState.APPROVED, commit = commit(12, 1))
        track(3)
        assertTrue(question() != asked, rows("select concat(id, ' ', status) from inquiry").toString())
        assertTrue("이전 커밋(${commit(12, 1).take(7)})에 남긴 것이라" in comments.written.last(), comments.written.last())
        val written: Int = comments.written.size
        repeat(3) {
            change(12) { it }
            track(1)
        }
        assertEquals("$written []", "${comments.written.size} ${pullRequests.merged}")

        review("1. 비밀번호를 로그에 남긴다.\nVERDICT: FIX")
        push(12, 3)
        track(2)
        submit(ReviewState.APPROVED)
        runNextTask.execute()
        track(3)
        assertEquals(emptyList<String>(), pullRequests.merged.toList())
        assertTrue("@$me" in comments.written.last() && "비밀번호를 로그에 남긴다" in comments.written.last(), comments.written.last())
    }

    @Test
    @DisplayName("리뷰를 취소한 PR에 Approve하면 리뷰 결과가 없다고 알리고 묻는다. 그것을 보고 다시 Approve하면 병합한다")
    fun asksAfterCanceledReview() {
        turnOn()
        list(12)
        track(2)
        cancelTask.execute(taskOf(12), viewer)
        track(2)
        submit(ReviewState.APPROVED)
        track(3)
        assertEquals(emptyList<String>(), pullRequests.merged.toList())
        assertTrue("리뷰를 취소해" in rows("select background from inquiry where id = ${question().value}").single(), rows("select background from inquiry").toString())

        submit(ReviewState.APPROVED)
        track(3)
        assertEquals("[12 ${commit(12, 1)}] 0", "${pullRequests.merged} ${agentRunner.ran.size}")
    }

    @Test
    @DisplayName("답으로 받은 Approve를 병합하기 전에 취소(Dismiss)하면 병합하지 않고 다시 묻는다")
    fun asksAgainAfterDismissal() {
        turnOn()
        hold()
        val task: TaskId = open(12)
        track()
        // 다른 검사를 기다리느라 병합하지 못한다.
        change(12) { it.copy(mergeability = Mergeability.BLOCKED) }
        val review: Remark = submit(ReviewState.APPROVED)
        track(2)
        assertTrue(rows("select status from inquiry").single() == "ANSWERED", state(task))
        dismiss(review)
        change(12) { it.copy(mergeability = Mergeability.READY) }
        track(3)
        assertEquals(emptyList<String>(), pullRequests.merged.toList())
        assertTrue("취소(Dismiss)" in rows("select background from inquiry where id = ${question().value}").single(), rows("select background from inquiry").toString())

        submit(ReviewState.APPROVED)
        track(2)
        assertEquals(listOf("12 ${commit(12, 1)}"), pullRequests.merged)
    }

    @Test
    @DisplayName("결정할 수 없는 사람의 리뷰와, 의견만 남긴 리뷰(Comment)는 답이 아니다")
    fun ignoresOthers() {
        turnOn()
        hold()
        open(12)
        track()
        val asked: InquiryId = question()
        submit(ReviewState.APPROVED, login = "stranger", association = "NONE", id = 50)
        submit(ReviewState.APPROVED, login = AUTHOR, association = "NONE", id = 51)
        submit(ReviewState.APPROVED, login = "colleague", association = "COLLABORATOR", id = 99)
        submit(ReviewState.CHANGES_REQUESTED, login = "stranger", association = "NONE", id = 50)
        submit(ReviewState.COMMENTED, "좋아 보여요. 병합해도 되겠어요", id = 7)
        track(3)
        assertEquals(emptyList<String>(), pullRequests.merged.toList())
        assertEquals("$asked OPEN", "${question()} ${rows("select status from inquiry where id = ${asked.value}").single()}")
    }

    @Test
    @DisplayName("판정만 하는 저장소에서는 Approve해도 병합하지 않고 묻지도 않는다")
    fun onlyReports() {
        turnOn(OutsideReview.REVIEW)
        open(12)
        submit(ReviewState.APPROVED)
        track(3)
        submit(ReviewState.CHANGES_REQUESTED, "이름을 줄여 주세요")
        track(3)
        assertEquals("[] []", "${pullRequests.merged} ${rows("select id from inquiry")}")
    }

    @Test
    @DisplayName("리뷰어가 고칠 것을 적어 돌려보낸 PR도 최종 결정권자가 그 판정을 보고 Approve하면 병합한다")
    fun overridesFindings() {
        turnOn()
        review("1. 동시에 부르면 틀린다.\nVERDICT: FIX")
        val task: TaskId = open(12)
        track(2)
        assertTrue(state(task).startsWith("RETURNED 수정이 필요하다고 판정했습니다."), state(task))
        assertTrue(comments.written.any { "Approve로 리뷰하면 현재 코드를 그대로 병합합니다" in it }, comments.written.toString())

        submit(ReviewState.APPROVED)
        track(2)
        assertEquals(listOf("12 ${commit(12, 1)}"), pullRequests.merged)
        assertEquals("ANSWERED $me", rows("select concat(status, ' ', answered_by) from inquiry").single())
    }

    @Test
    @DisplayName("CI가 실패했으면 Approve해도 병합하지 않는다. 통과하면 병합한다")
    fun waitsForCi() {
        turnOn()
        hold()
        open(12)
        track()
        ciRuns.status = { CiStatus.FAILED }
        submit(ReviewState.APPROVED)
        track(3)
        assertEquals(emptyList<String>(), pullRequests.merged.toList())
        ciRuns.status = { CiStatus.PASSED }
        change(12) { it }
        track(3)
        assertEquals(listOf("12 ${commit(12, 1)}"), pullRequests.merged)
    }

    @Test
    @DisplayName("승인으로 처리하지 않는다고 알린 Approve는 막던 이유가 사라져도 쓰지 않는다. 다시 Approve해야 병합한다")
    fun keepsRefusal() {
        turnOn()
        review("1. 비밀번호를 로그에 남긴다.\nVERDICT: FIX")
        list(12)
        track(2)
        submit(ReviewState.APPROVED)
        runNextTask.execute()
        track(2)
        assertTrue(comments.written.any { "병합 승인으로 처리하지 않았습니다" in it }, comments.written.toString())
        review(T3)
        say("/ade 지적이 틀렸습니다. 다시 봐 주세요", login = AUTHOR, association = "NONE")
        runReview()
        track(3)
        assertEquals(emptyList<String>(), pullRequests.merged.toList())
        question()

        push(12, 2)
        ciRuns.status = { null }
        track(2)
        jdbcClient.sql("update auto_merge set head_since = head_since - interval 31 minute").update()
        track()
        submit(ReviewState.APPROVED)
        runNextTask.execute()
        track(2)
        assertTrue("이 내용을 알리기 전에 남긴 것이라" in background(), background())
        ciRuns.status = { CiStatus.PASSED }
        change(12) { it }
        track(3)
        assertEquals(emptyList<String>(), pullRequests.merged.toList())
        submit(ReviewState.APPROVED)
        track(2)
        assertEquals(listOf("12 ${commit(12, 2)}"), pullRequests.merged)
    }

    @Test
    @DisplayName("병합까지 맡기기 전에 한 Approve로는 병합하지 않는다. 이유를 적어 묻고, 고칠 것이 있으면 올린 쪽을 기다린다")
    fun ignoresApprovalBeforeTurnedOn() {
        val project: Project = turnOn(OutsideReview.REVIEW)
        review(T3)
        open(12)
        track(2)
        submit(ReviewState.APPROVED)
        track(2)
        chooseOutsideReview.execute(viewer, project.id, OutsideReview.MERGE)
        track(3)
        assertEquals(emptyList<String>(), pullRequests.merged.toList())
        assertTrue("프로젝트의 병합 설정을 변경하기 전에 남긴 것이라" in background(), background())

        chooseOutsideReview.execute(viewer, project.id, OutsideReview.REVIEW)
        review("1. 비밀번호를 로그에 남긴다.\nVERDICT: FIX")
        push(12, 2)
        runReview()
        track(2)
        submit(ReviewState.APPROVED)
        chooseOutsideReview.execute(viewer, project.id, OutsideReview.MERGE)
        track(3)
        assertEquals("RETURNED [] 0", "${state(taskOf(12)).substringBefore(' ')} ${pullRequests.merged} ${rows("select id from inquiry where status = 'OPEN'").size}")
    }

    @Test
    @DisplayName("ADE가 PR을 확인하기 전에 한 Approve도 받지 않는 이유를 알린다")
    fun tellsApprovalBeforeAttached() {
        turnOn()
        review(T3)
        list(12)
        submit(ReviewState.APPROVED)
        runReview()
        track(2)
        assertEquals(emptyList<String>(), pullRequests.merged.toList())
        assertTrue("ADE가 이 PR을 확인하기 전에 남긴 것이라" in background(), background())
    }

    @Test
    @DisplayName("이전 commit에 한 Approve가 있어도, 고칠 것이 있는 새 commit마다 결정권자를 부르지 않는다")
    fun doesNotCallForStaleApproval() {
        turnOn()
        review("1. 비밀번호를 로그에 남긴다.\nVERDICT: FIX")
        ciRuns.status = { CiStatus.RUNNING }
        list(12)
        track(2)
        submit(ReviewState.APPROVED)
        ciRuns.status = { CiStatus.PASSED }
        for (version in 2..3) {
            push(12, version)
            runReview()
            track(2)
            jdbcClient.sql("update auto_merge set updated_at = updated_at - interval 11 minute").update()
            track(2)
        }
        assertEquals("2 0", "${comments.written.size} ${rows("select id from inquiry").size}")
    }

    @Test
    @DisplayName("리뷰하는 동안 결정권자가 Request changes를 남겼으면, 끝나기 전에 결정권자를 바꿔도 자동 병합하지 않는다")
    fun keepsRejectionWhileReviewing() {
        val project: Project = turnOn()
        chooseOutsideReview.execute(viewer, project.id, OutsideReview.MERGE, "boss")
        list(12)
        track(2)
        submit(ReviewState.CHANGES_REQUESTED, login = "boss", association = "COLLABORATOR", id = 55)
        track()
        chooseOutsideReview.execute(viewer, project.id, OutsideReview.MERGE, "")
        runNextTask.execute()
        track(3)
        assertEquals("HELD []", "${state(taskOf(12)).substringBefore(' ')} ${pullRequests.merged}")
        assertTrue("boss가 변경을 요청했습니다" in background(), background())
        submit(ReviewState.APPROVED)
        track(2)
        assertEquals(1, pullRequests.merged.size)
    }

    @Test
    @DisplayName("협업자가 Request changes를 남겼다가 Approve로 바꿨으면, 그 뒤에 규칙을 저장해도 거절한 것으로 보지 않는다")
    fun ignoresReconsideredRejection() {
        val project: Project = turnOn()
        ciRuns.status = { CiStatus.RUNNING }
        list(12)
        track(2)
        submit(ReviewState.CHANGES_REQUESTED, "이름을 줄여 주세요", login = "colleague", association = "COLLABORATOR", id = 99)
        submit(ReviewState.APPROVED, login = "colleague", association = "COLLABORATOR", id = 99)
        saveRule(project)
        ciRuns.status = { CiStatus.PASSED }
        change(12) { it }
        runReview()
        track(3)
        assertEquals("1 0", "${pullRequests.merged.size} ${rows("select id from inquiry").size}")
    }

    @Test
    @DisplayName("승인을 받아 둔 PR에 협업자가 Request changes를 남긴 뒤 규칙을 저장하면, 말없이 멈추지 않고 결정권자에게 다시 묻는다")
    fun asksAboutColleagueAfterSave() {
        val project: Project = turnOn()
        review(T3)
        open(12)
        track()
        change(12) { it.copy(mergeability = Mergeability.BLOCKED) }
        submit(ReviewState.APPROVED)
        track(2)
        submit(ReviewState.CHANGES_REQUESTED, login = "colleague", association = "COLLABORATOR", id = 99)
        track()
        saveRule(project)
        change(12) { it.copy(mergeability = Mergeability.READY) }
        track(3)
        assertEquals(emptyList<String>(), pullRequests.merged.toList())
        assertTrue("colleague가 변경을 요청했습니다" in background(), background())
        submit(ReviewState.APPROVED)
        track(2)
        assertEquals(1, pullRequests.merged.size)
    }

    @Test
    @DisplayName("수정이 필요하다는 판정을 보고 Approve했는데 병합하기 전에 규칙을 바꿨으면, 말없이 멈추지 않고 이유를 적어 묻는다")
    fun asksAboutOverrideAfterSave() {
        val project: Project = turnOn()
        review("1. 비밀번호를 로그에 남긴다.\nVERDICT: FIX")
        open(12)
        track(2)
        ciRuns.status = { CiStatus.RUNNING }
        change(12) { it }
        track()
        submit(ReviewState.APPROVED)
        track()
        saveRule(project)
        ciRuns.status = { CiStatus.PASSED }
        change(12) { it }
        track(3)
        assertEquals(emptyList<String>(), pullRequests.merged.toList())
        assertTrue("프로젝트의 병합 설정을 변경하기 전에 남긴 것이라" in background(), background())
        submit(ReviewState.APPROVED)
        track(2)
        assertEquals(1, pullRequests.merged.size)
    }

    @Test
    @DisplayName("CI를 기다리는 동안 Request changes를 남겼다가 /ade로 다시 시키면, CI를 통과하는 대로 리뷰한다")
    fun reviewsAfterReconsidering() {
        turnOn()
        ciRuns.status = { CiStatus.RUNNING }
        list(12)
        track(2)
        submit(ReviewState.CHANGES_REQUESTED, "이름을 줄여 주세요")
        track()
        post("/ade 다시 보니 괜찮습니다. 리뷰해 주세요")
        track()
        ciRuns.status = { CiStatus.PASSED }
        track(3)
        assertEquals("QUEUED", rows("select status from task").single())
    }

    @Test
    @DisplayName("다시 한 리뷰를 취소한 뒤에 물을 때, 앞의 리뷰 결과가 있으면 없다고 적지 않는다")
    fun describesCanceledRereview() {
        turnOn()
        hold()
        open(12)
        track()
        say("/ade 다시 봐 주세요", login = AUTHOR, association = "NONE")
        track(2)
        cancelTask.execute(taskOf(12), viewer)
        track()
        submit(ReviewState.APPROVED)
        track(2)
        assertTrue("마지막 리뷰는 취소됐습니다" in background() && "리뷰 결과가 없습니다" !in background(), background())
        submit(ReviewState.APPROVED)
        track(2)
        assertEquals(listOf("12 ${commit(12, 1)}"), pullRequests.merged)
    }

    @Test
    @DisplayName("최종 결정권자가 직접 연 PR에는 GitHub에서 Approve할 수 없다고 알리고 다른 방법을 적는다")
    fun guidesOwnAuthor() {
        turnOn()
        pullRequests.read = { number ->
            with(pulls.getValue(number)) {
                PullRequestSnapshot(PullRequestState.OPEN, head, FakePullRequests.OPENED_AT, null, updatedAt, conflicted = false, isDraft = false, baseBranch = "main", mergeability = Mergeability.READY, title = "제목", body = "", author = me)
            }
        }
        hold()
        open(12)
        track()
        val asked: String = comments.written.single { "답변이 필요합니다" in it }
        assertTrue("본인이 연 PR에는 GitHub에서 Approve나 Request changes를 남길 수 없습니다" in asked && "/ade ${question().label}" in asked, asked)
        assertFalse("이 PR에 Approve 리뷰를" in asked, asked)
    }

    private fun saveRule(project: Project) { saveAutoMerge.execute(viewer, project.id, getAutoMerge.execute(viewer, project.id).copy(maxLines = 301)) }

    // 열린 질문에 적은 까닭.
    private fun background(): String = rows("select background from inquiry where id = ${question().value}").single()

    companion object {
        private const val T3 = "쓰던 방식을 바꾼다.\nGRADE: T3\nVERDICT: MERGE"
    }
}
