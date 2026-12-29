package com.ade.storage

import com.ade.domain.ChangedFile
import com.ade.domain.CommitAuthor
import com.ade.domain.GitHubUnavailableException
import com.ade.domain.MergeMethod
import com.ade.domain.MergeResult
import com.ade.domain.Mergeability
import com.ade.domain.OpenPullRequest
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
    private val pullRequests = HttpPullRequests(testGitHubApi(gitHub.url, FakeGitHub.TOKEN), BotAuthors())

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
    @DisplayName("작업의 것이 아닌 branch로도 PR을 열고 찾는다")
    fun opensAndFindsByBranch() {
        assertEquals("${FakeGitHub.PR_URL}/1", pullRequests.open(SAMPLE, "ade/revert-tsk_1", "main", "되돌리기", "본문"))
        assertEquals("""{"title":"되돌리기","head":"ade/revert-tsk_1","base":"main","body":"본문"}""", gitHub.pullRequests.single().toString())
        assertEquals("${FakeGitHub.PR_URL}/1", pullRequests.find(SAMPLE, "ade/revert-tsk_1"))
        assertNull(pullRequests.find(task("tsk_1")))
    }

    @Test
    @DisplayName("기준 branch로 보낸 열린 PR을 끝까지 읽는다. fork에서 보낸 것과 초안을 가린다. branch의 이름에 주소로 쓸 수 없는 글자가 있어도 된다")
    fun listsOpen() {
        val base = "release/1.0&state=all"
        (1..101).forEach { pullRequests.open(SAMPLE, "fix/$it", base, "제목 $it", "본문") }
        pullRequests.open(SAMPLE, "other", "main", "제목", "본문")
        gitHub.changes[1] = mapOf("closed_at" to "2026-01-02T00:00:00Z")
        gitHub.forks += 2
        gitHub.drafts += 3

        val found: List<OpenPullRequest> = pullRequests.findOpen(SAMPLE, base)

        assertEquals((2..101).toList(), found.map { it.number })
        assertEquals(listOf("fix/2 제목 2 false false", "fix/3 제목 3 true true", "fix/4 제목 4 true false"), found.take(3).map { "${it.headBranch} ${it.title} ${it.isFromSameRepository} ${it.isDraft}" })
        assertEquals("${FakeGitHub.PR_URL}/2 2026-01-01T00:00:00Z", "${found.first().url} ${found.first().openedAt}")
        assertEquals("제목 2 본문 octo false", pullRequests.read(SAMPLE, 2).let { "${it.title} ${it.body} ${it.author} ${it.isByBot}" })
        gitHub.bots += 3
        assertEquals(true, pullRequests.read(SAMPLE, 3).isByBot)
        gitHub.failure = 404
        assertThrows(IllegalStateException::class.java) { pullRequests.findOpen(SAMPLE, base) }
    }

    @Test
    @DisplayName("GitHub가 거절하면 PR이 없는 것으로 보지 않고 예외를 던진다")
    fun failsOnError() {
        listOf(301, 401, 403, 404).forEach { status ->
            gitHub.failure = status
            assertThrows(IllegalStateException::class.java, { pullRequests.find(task("tsk_1")) }, "$status")
            assertThrows(IllegalStateException::class.java, { pullRequests.open(task("tsk_1"), "제목", "본문") }, "$status")
            assertThrows(IllegalStateException::class.java, { pullRequests.read(SAMPLE, 1) }, "$status")
        }
        gitHub.failure = 500
        assertThrows(GitHubUnavailableException::class.java) { pullRequests.find(task("tsk_1")) }
        assertThrows(GitHubUnavailableException::class.java) { pullRequests.open(task("tsk_1"), "제목", "본문") }
        assertThrows(GitHubUnavailableException::class.java) { pullRequests.read(SAMPLE, 1) }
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
            val found: PullRequestSnapshot = pullRequests.read(SAMPLE, 1)
            return "${found.state} ${found.headCommit} ${found.endedAt} from ${found.openedAt}"
        }

        assertEquals("OPEN head of ade/task-tsk_1 null from 2026-01-01T00:00:00Z", read())
        // 병합한 PR에는 닫은 때도 함께 온다.
        assertEquals("MERGED head of ade/task-tsk_1 2026-01-01T00:00:00Z from 2026-01-01T00:00:00Z", read("merged_at" to "2026-01-01T00:00:00Z", "closed_at" to "2026-01-01T00:00:01Z"))
        assertEquals("CLOSED head of ade/task-tsk_1 2026-01-02T00:00:00Z from 2026-01-01T00:00:00Z", read("closed_at" to "2026-01-02T00:00:00Z"))
        assertThrows(IllegalStateException::class.java) { pullRequests.read(SAMPLE, 2) }

        // 병합할 수 없으면 충돌한 것이다. 아직 계산하지 않았으면 모른다.
        fun conflicted(mergeable: Boolean?): Boolean? {
            gitHub.mergeableOf = { mergeable }
            return pullRequests.read(SAMPLE, 1).conflicted
        }
        assertEquals(listOf(false, true, null), listOf(true, false, null).map { conflicted(it) })
        // GitHub는 병합한 PR의 충돌을 계산하지 않는다.
        gitHub.changes[1] = mapOf("merged_at" to "2026-01-01T00:00:00Z")
        assertEquals(null, conflicted(true))
    }

    @Test
    @DisplayName("PR을 병합하지 않고 닫는다. 거절하면 닫은 것으로 보지 않는다")
    fun closes() {
        pullRequests.open(task("tsk_1"), "제목", "본문")
        gitHub.failure = 403
        assertThrows(IllegalStateException::class.java) { pullRequests.close(SAMPLE, 1) }
        gitHub.failure = null
        assertEquals("OPEN", pullRequests.read(SAMPLE, 1).state.name)
        // 이미 닫은 것을 또 닫아도 된다.
        repeat(2) { pullRequests.close(SAMPLE, 1) }
        assertEquals("CLOSED", pullRequests.read(SAMPLE, 1).state.name)
    }

    @Test
    @DisplayName("서버의 commit과 기준 branch를 합친 commit을 빼고 센다. 100개가 넘으면 이어서 읽는다")
    fun countsPersonCommits() {
        assertEquals(0, pullRequests.countPersonCommits(SAMPLE, 1))

        gitHub.commits = listOf(CommitAuthor.UNLINKED.email to 1, BOT.email to 1, BOT.email to 2, "octo@example.com" to 2) + List(120) { "octo@example.com" to 1 }
        assertEquals(120, pullRequests.countPersonCommits(SAMPLE, 1))

        // 다른 봇의 커밋은 서버의 것이 아니다.
        gitHub.commits = listOf(BOT.email to 1, "8+other[bot]@users.noreply.github.com" to 1)
        assertEquals(1, pullRequests.countPersonCommits(SAMPLE, 1))

        // 합친 commit은 서버와, 서버가 시킨 GitHub의 것만 뺀다.
        gitHub.commits = listOf(CommitAuthor.UNLINKED.email to 2, "1+ade[bot]@users.noreply.github.com" to 2, "octo@example.com" to 2, "octo@example.com" to 1)
        assertEquals(1, pullRequests.countPersonMerges(SAMPLE, 1))
    }

    @Test
    @DisplayName("병합하는 데 볼 것을 읽는다: 초안, 기준 branch, 보호 규칙, 바뀐 파일, 뒤처진 commit의 수")
    fun readsForMerge() {
        pullRequests.open(task("tsk_1"), "제목", "본문")
        val states: Map<String, Mergeability> = listOf("clean", "has_hooks", "behind", "blocked", "draft", "unstable", "dirty", "unknown").associateWith { state ->
            gitHub.mergeableStateOf = { state }
            pullRequests.read(SAMPLE, 1).mergeability
        }
        assertEquals("READY READY READY BLOCKED BLOCKED UNSTABLE UNKNOWN UNKNOWN", states.values.joinToString(" "))
        val found: PullRequestSnapshot = pullRequests.read(SAMPLE, 1)
        // 병합하기 전의 merge_commit_sha는 시험 삼아 합친 것이다.
        assertEquals("false develop null", "${found.isDraft} ${found.baseBranch} ${found.mergeCommit}")

        gitHub.files = List(100) { mapOf("filename" to "a$it.kt", "status" to "modified", "additions" to 2, "deletions" to 1, "patch" to "+a") } +
            mapOf("filename" to "new.png", "previous_filename" to "old.png", "status" to "renamed", "additions" to 0, "deletions" to 0) + mapOf("filename" to "gone.kt", "status" to "removed", "additions" to 0, "deletions" to 4, "patch" to "-a")
        val files: List<ChangedFile> = pullRequests.findFiles(SAMPLE, 1)
        assertEquals(102, files.size)
        assertEquals(listOf("a0.kt null false 3 +a", "new.png old.png false 0 null", "gone.kt null true 4 -a"), listOf(files[0], files[100], files[101]).map { "${it.path} ${it.previousPath} ${it.removed} ${it.lines} ${it.patch}" })

        gitHub.behindOf = { if (it == "head") 3 else 0 }
        assertEquals("${gitHub.baseHead} 3", pullRequests.compareToBase(SAMPLE, "release/1.0", "head").let { "${it.baseCommit} ${it.behind}" })
        // commit으로 읽은 것도 같다. 쪽을 넘기지 않아도 모두 온다.
        assertEquals(files.map { "${it.path} ${it.previousPath} ${it.removed} ${it.lines} ${it.patch}" }, pullRequests.findChanges(SAMPLE, "release/1.0", "head").map { "${it.path} ${it.previousPath} ${it.removed} ${it.lines} ${it.patch}" })
    }

    @Test
    @DisplayName("본 commit일 때만 합치고 병합한다. 바뀌었으면 다시 보게 하고, 거절하면 이유를 돌려주고, 닿지 않으면 예외다")
    fun merges() {
        pullRequests.open(task("tsk_1"), "제목", "본문")
        gitHub.headOf = { "head" }
        fun merge(head: String = "head"): String = when (val result: MergeResult = pullRequests.merge(SAMPLE, 1, head, MergeMethod.SQUASH, "제목 (#1)", "설명")) {
            is MergeResult.Merged -> "merged ${result.commit}"
            MergeResult.Moved -> "moved"
            is MergeResult.Refused -> result.reason
        }

        assertNull(pullRequests.updateBranch(SAMPLE, 1, "head"))
        assertEquals("expected head sha didn't match current head ref.", pullRequests.updateBranch(SAMPLE, 1, "old"))
        assertEquals(listOf("""1 {"expected_head_sha":"head"}"""), gitHub.updates.toList())

        assertEquals("moved", merge(head = "old"))
        gitHub.mergeableOf = { false }
        assertEquals("Pull Request is not mergeable", merge())
        gitHub.refusal = "Base branch was modified. Review and try the merge again."
        assertEquals("moved", merge())
        listOf(500, 429).forEach { status ->
            gitHub.failure = status
            assertThrows(GitHubUnavailableException::class.java, { merge() }, "$status")
            assertThrows(GitHubUnavailableException::class.java, { pullRequests.updateBranch(SAMPLE, 1, "head") }, "$status")
            assertThrows(GitHubUnavailableException::class.java, { pullRequests.findFiles(SAMPLE, 1) }, "$status")
        }
        gitHub.failure = 401
        assertThrows(IllegalStateException::class.java) { merge() }
        gitHub.failure = null
        gitHub.mergeableOf = { true }

        assertEquals("merged ${FakeRepository.MERGE_COMMIT}", merge())
        assertEquals(listOf("""1 {"sha":"head","merge_method":"squash","commit_title":"제목 (#1)","commit_message":"설명"}"""), gitHub.merges.toList())
        assertEquals("MERGED ${FakeRepository.MERGE_COMMIT}", pullRequests.read(SAMPLE, 1).let { "${it.state} ${it.mergeCommit}" })
    }

    private fun task(id: String) =
        Task(TaskId(id), "octo/sample", 12, null, null, "agent", "develop", TaskStatus.PUSHED, false, null, null, Instant.EPOCH, Instant.EPOCH)
}
