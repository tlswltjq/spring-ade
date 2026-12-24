package com.ade.storage

import com.ade.domain.PullRequestRejectedException
import com.ade.domain.Task
import com.ade.domain.TaskId
import com.ade.domain.TaskStatus
import java.time.Instant
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test

class HttpPullRequestsTest {
    private val gitHub = FakeGitHub()
    private val pullRequests = HttpPullRequests(gitHub.connection())

    @AfterEach
    fun stop() = gitHub.close()

    @Test
    @DisplayName("작업의 branch에서 기준 branch로 PR을 열고, 그 branch의 PR만 찾는다")
    fun opensAndFinds() {
        assertNull(pullRequests.find(task("tsk_1")))

        assertEquals("${FakeGitHub.PR_URL}/1", pullRequests.open(task("tsk_1"), "제목", "본문"))

        assertEquals(
            """{"title":"제목","head":"ade/task-tsk_1","base":"develop","body":"본문"}""",
            gitHub.pullRequests.single().toString(),
        )
        assertEquals("${FakeGitHub.PR_URL}/1", pullRequests.find(task("tsk_1")))
        assertNull(pullRequests.find(task("tsk_2")))
        assertEquals(setOf<String?>("Bearer ${FakeGitHub.TOKEN}"), gitHub.authorizations)
    }

    @Test
    @DisplayName("GitHub가 거절하면 PR이 없는 것으로 보지 않고 예외를 던진다")
    fun failsOnError() {
        listOf(301, 401, 403, 404, 500).forEach { status ->
            gitHub.failure = status
            assertThrows(IllegalStateException::class.java, { pullRequests.find(task("tsk_1")) }, "$status")
            assertThrows(IllegalStateException::class.java, { pullRequests.open(task("tsk_1"), "제목", "본문") }, "$status")
        }
    }

    @Test
    @DisplayName("다시 해도 같은 거절(422)이면 GitHub가 알려 준 이유를 담는다")
    fun failsWithReasonWhenRejected() {
        fun rejection(): String =
            assertThrows(PullRequestRejectedException::class.java) { pullRequests.open(task("tsk_1"), "제목", "본문") }.reason

        pullRequests.open(task("tsk_1"), "제목", "본문")
        assertEquals("A pull request already exists for octo:ade/task-tsk_1.", rejection())

        gitHub.failure = 422
        assertEquals("거절", rejection())

        gitHub.errors = listOf(mapOf("resource" to "PullRequest", "field" to "base", "code" to "invalid"))
        assertEquals("base invalid", rejection())
    }

    private fun task(id: String) =
        Task(TaskId(id), "octo/sample", 12, null, null, "agent", "develop", TaskStatus.PUSHED, false, null, null, Instant.EPOCH, Instant.EPOCH)
}
