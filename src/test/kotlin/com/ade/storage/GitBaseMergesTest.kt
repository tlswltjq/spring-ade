package com.ade.storage

import com.ade.domain.Task
import com.ade.domain.TaskId
import com.ade.domain.TaskKind
import com.ade.domain.TaskPreparationException
import com.ade.domain.TaskStatus
import com.ade.domain.WorkspaceRoot
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.time.Instant
import kotlin.io.path.writeText
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir

// 임시 폴더의 git 저장소를 GitHub 대신 쓴다. PR의 commit은 GitHub처럼 refs/pull/7/head에 둔다.
class GitBaseMergesTest(
    @param:TempDir private val temp: Path,
) {
    private val git = CommandLine("git", Duration.ofMinutes(1))
    private val origin: Path = temp.resolve("remote/octo/sample.git")
    private val baseMerges = GitBaseMerges(testClones(temp.resolve("remote").toUri().toString().trimEnd('/'), WorkspaceRoot(temp.resolve("ade"))))
    private val now: Instant = Instant.parse("2026-01-01T00:00:00Z")
    private val task = Task(TaskId("tsk_1"), "octo/sample", 7, null, null, null, "main", TaskStatus.PR_OPENED, false, null, "https://github.com/octo/sample/pull/7", now, now, kind = TaskKind.REVIEW)
    private lateinit var head: String

    @BeforeEach
    fun createOrigin() {
        Files.createDirectories(origin)
        run("init", "--quiet", "--initial-branch=main")
        commit("first", "a.txt" to "1\n2\n3\n4\n5\n", "b.txt" to "b\n")
        run("checkout", "--quiet", "-b", "work")
        head = commit("work", "a.txt" to "1\n2\n3\n4\n다섯\n")
    }

    @Test
    @DisplayName("기준 branch를 한 번이나 여러 번 합치기만 했으면 같은 변경이다. 그 뒤에 기준 branch가 더 나아가도 같다")
    fun acceptsBaseMerges() {
        onMain("b.txt" to "b2\n")
        val once: String = merge("main")
        assertTrue(isOnlyBase(once))
        onMain("a.txt" to "하나\n2\n3\n4\n5\n")
        val twice: String = merge("main")
        onMain("b.txt" to "b3\n")
        assertTrue(isOnlyBase(twice))
        assertFalse(baseMerges.isOnlyBase(task, 7, from = twice, to = head.also { publish(it) }))
    }

    @Test
    @DisplayName("아무것도 바꾸지 않은 commit을 더했으면 같은 변경이다. 기준 branch를 합친 것과 섞여 있어도 같다")
    fun acceptsEmptyCommits() {
        run(*AUTHOR, "commit", "--quiet", "--allow-empty", "-m", "CI를 다시 돌린다")
        assertTrue(isOnlyBase(tip()))
        onMain("b.txt" to "b2\n")
        merge("main")
        run(*AUTHOR, "commit", "--quiet", "--allow-empty", "-m", "한 번 더")
        assertTrue(isOnlyBase(tip()))
        assertFalse(isOnlyBase(commit("바꾼다", "a.txt" to "1\n2\n3\n4\n여섯\n")))
    }

    @Test
    @DisplayName("코드는 그대로 두고 마지막 commit만 다시 썼으면 같은 변경이다. 부모가 다르면 코드가 같아도 다른 변경이다")
    fun acceptsAmend() {
        assertTrue(isOnlyBase(head))
        run(*AUTHOR, "commit", "--quiet", "--amend", "-m", "제목만 고친다")
        assertTrue(isOnlyBase(tip()))
        onMain("b.txt" to "b2\n")
        assertTrue(isOnlyBase(merge("main")))

        run("reset", "--quiet", "--hard", head)
        origin.resolve("b.txt").writeText("몰래 바꾼 것\n")
        run("add", "--all")
        run(*AUTHOR, "commit", "--quiet", "--amend", "-m", "work")
        assertFalse(isOnlyBase(tip()))

        run("checkout", "--quiet", "-b", "other", "$head~1")
        commit("other", "c.txt" to "c\n")
        run("checkout", "--quiet", "work")
        run("reset", "--quiet", "--hard", head)
        run(*AUTHOR, "merge", "--quiet", "-s", "ours", "-m", "merge", "other")
        assertFalse(isOnlyBase(tip()))
    }

    @Test
    @DisplayName("PR의 commit을 받지 못하면 다른 변경으로 보지 않고 던진다")
    fun throwsWithoutCommit() {
        assertThrows<TaskPreparationException> { baseMerges.isOnlyBase(task, 7, from = head, to = head) }
    }

    @Test
    @DisplayName("합치면서 다른 것을 바꿨거나, 충돌을 풀었거나, 합친 뒤에 commit을 더했으면 다른 변경이다. commit의 제목은 믿지 않는다")
    fun refusesExtraChanges() {
        onMain("b.txt" to "b2\n")
        run(*AUTHOR, "merge", "--quiet", "--no-ff", "--no-commit", "main")
        origin.resolve("b.txt").writeText("몰래 바꾼 것\n")
        run("add", "--all")
        run(*AUTHOR, "commit", "--quiet", "-m", "Merge branch 'main' into work")
        assertFalse(isOnlyBase(tip()))

        run("reset", "--quiet", "--hard", head)
        merge("main")
        assertFalse(isOnlyBase(commit("Merge branch 'main' into work", "b.txt" to "더한 것\n")))

        run("reset", "--quiet", "--hard", head)
        onMain("a.txt" to "1\n2\n3\n4\nfive\n")
        git.runBounded(origin, *AUTHOR, "merge", "--quiet", "main", maxBytes = 65_536, successCodes = setOf(0, 1))
        assertFalse(isOnlyBase(commit("Merge branch 'main' into work", "a.txt" to "1\n2\n3\n4\n다섯\n")))
    }

    @Test
    @DisplayName("기준 branch에 없는 commit을 합쳤거나, 앞의 commit을 버리고 새로 올렸거나, 없는 commit이면 다른 변경이다")
    fun refusesOtherHistory() {
        run("checkout", "--quiet", "-b", "other", "main")
        commit("other", "c.txt" to "c\n")
        run("checkout", "--quiet", "work")
        assertFalse(isOnlyBase(merge("other")))

        run("reset", "--quiet", "--hard", head)
        onMain("b.txt" to "b2\n")
        run(*AUTHOR, "rebase", "--quiet", "main")
        assertFalse(isOnlyBase(tip()))
        assertFalse(baseMerges.isOnlyBase(task, 7, from = head, to = "f".repeat(40)))
    }

    @Test
    @DisplayName("공통 조상이 없는 것을 합쳤으면 다른 변경이다. git이 합치지 못한다고 해도 실패하지 않는다")
    fun refusesUnrelatedHistory() {
        run("checkout", "--quiet", "--orphan", "unrelated")
        run("rm", "-rfq", ".")
        commit("unrelated", "x.txt" to "x\n")
        run(*AUTHOR, "merge", "--quiet", "--allow-unrelated-histories", "--no-ff", "-m", "merge", "main")
        assertFalse(isOnlyBase(tip()))
    }

    private fun isOnlyBase(to: String): Boolean {
        publish(to)
        return baseMerges.isOnlyBase(task, 7, from = head, to)
    }

    private fun publish(commit: String) {
        run("update-ref", "refs/pull/7/head", commit)
    }

    private fun onMain(vararg files: Pair<String, String>) {
        run("checkout", "--quiet", "main")
        commit("main", *files)
        run("checkout", "--quiet", "work")
    }

    private fun merge(branch: String): String {
        run(*AUTHOR, "merge", "--quiet", "--no-ff", "-m", "merge", branch)
        return tip()
    }

    private fun commit(message: String, vararg files: Pair<String, String>): String {
        files.forEach { (path, text) -> origin.resolve(path).writeText(text) }
        run("add", "--all")
        run(*AUTHOR, "commit", "--quiet", "-m", message)
        return tip()
    }

    private fun tip(): String = run("rev-parse", "HEAD").trim()

    private fun run(vararg arguments: String): String = git.run(origin, *arguments)

    companion object {
        private val AUTHOR = arrayOf("-c", "user.name=dev", "-c", "user.email=dev@example.com")
    }
}
