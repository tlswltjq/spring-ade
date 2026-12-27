package com.ade.storage

import com.ade.domain.GitHubUnavailableException
import com.ade.domain.PullRequestRejectedException
import com.ade.domain.PullRequestSnapshot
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
        listOf(301, 401, 403, 404).forEach { status ->
            gitHub.failure = status
            assertThrows(IllegalStateException::class.java, { pullRequests.find(task("tsk_1")) }, "$status")
            assertThrows(IllegalStateException::class.java, { pullRequests.open(task("tsk_1"), "제목", "본문") }, "$status")
            assertThrows(IllegalStateException::class.java, { pullRequests.read("octo/sample", 1) }, "$status")
        }
        gitHub.failure = 500
        assertThrows(GitHubUnavailableException::class.java) { pullRequests.find(task("tsk_1")) }
        assertThrows(GitHubUnavailableException::class.java) { pullRequests.open(task("tsk_1"), "제목", "본문") }
        assertThrows(GitHubUnavailableException::class.java) { pullRequests.read("octo/sample", 1) }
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

    @Test
    @DisplayName("열려 있는지, 병합했는지, 병합하지 않고 닫았는지를 끝난 때와 함께 읽는다")
    fun readsState() {
        pullRequests.open(task("tsk_1"), "제목", "본문")
        gitHub.headOf = { "head of $it" }
        fun read(vararg changes: Pair<String, String>): String {
            gitHub.changes[1] = changes.toMap()
            val found: PullRequestSnapshot = pullRequests.read("octo/sample", 1)
            return "${found.state} ${found.headCommit} ${found.endedAt} from ${found.openedAt}"
        }

        assertEquals("OPEN head of ade/task-tsk_1 null from 2026-01-01T00:00:00Z", read())
        // 병합한 PR에는 닫은 때도 함께 온다.
        assertEquals("MERGED head of ade/task-tsk_1 2026-01-01T00:00:00Z from 2026-01-01T00:00:00Z", read("merged_at" to "2026-01-01T00:00:00Z", "closed_at" to "2026-01-01T00:00:01Z"))
        assertEquals("CLOSED head of ade/task-tsk_1 2026-01-02T00:00:00Z from 2026-01-01T00:00:00Z", read("closed_at" to "2026-01-02T00:00:00Z"))
        assertThrows(IllegalStateException::class.java) { pullRequests.read("octo/sample", 2) }

        // 병합할 수 없으면 충돌한 것이다. 아직 계산하지 않았으면 모른다.
        fun conflicted(mergeable: Boolean?): Boolean? {
            gitHub.mergeableOf = { mergeable }
            return pullRequests.read("octo/sample", 1).conflicted
        }
        assertEquals(listOf(false, true, null), listOf(true, false, null).map { conflicted(it) })
        // GitHub는 병합한 PR의 충돌을 계산하지 않는다.
        gitHub.changes[1] = mapOf("merged_at" to "2026-01-01T00:00:00Z")
        assertEquals(null, conflicted(true))
    }

    @Test
    @DisplayName("서버의 commit과 기준 branch를 합친 commit을 빼고 센다. 100개가 넘으면 이어서 읽는다")
    fun countsPersonCommits() {
        assertEquals(0, pullRequests.countPersonCommits("octo/sample", 1))

        gitHub.commits = listOf(SERVER_EMAIL to 1, "octo@example.com" to 2) + List(120) { "octo@example.com" to 1 }
        assertEquals(120, pullRequests.countPersonCommits("octo/sample", 1))
    }

    private fun task(id: String) =
        Task(TaskId(id), "octo/sample", 12, null, null, "agent", "develop", TaskStatus.PUSHED, false, null, null, Instant.EPOCH, Instant.EPOCH)
}
