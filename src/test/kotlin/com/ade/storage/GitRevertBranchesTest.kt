package com.ade.storage

import com.ade.domain.RevertPush
import com.ade.domain.WorkspaceRoot
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import kotlin.io.path.writeText
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

// 임시 폴더의 git 저장소를 GitHub 대신 쓴다.
class GitRevertBranchesTest(
    @param:TempDir private val temp: Path,
) {
    private val git = CommandLine("git", Duration.ofMinutes(1))
    private val origin: Path = temp.resolve("remote/octo/sample.git")
    private val branches = GitRevertBranches(testClones(temp.resolve("remote").toUri().toString().trimEnd('/'), WorkspaceRoot(temp.resolve("ade"))), BotAuthors())

    @BeforeEach
    fun createOrigin() {
        Files.createDirectories(origin)
        run("init", "--quiet", "--initial-branch=main")
        commit("가 나.txt" to "old\n", "b.txt" to "b\n")
    }

    @Test
    @DisplayName("병합한 것만 되돌리고 그 뒤의 commit은 남긴다. 합친 commit과 하나로 합친 commit이 같고, 다시 해도 된다")
    fun reverts() {
        run("checkout", "--quiet", "-b", "work")
        commit("가 나.txt" to "new\n")
        commit("added.txt" to "added\n")
        run("checkout", "--quiet", "main")
        commit("b.txt" to "b2\n")
        run(*AUTHOR, "merge", "--quiet", "--no-ff", "-m", "merge", "work")
        val merge: String = head()
        val squash: String = commit("b.txt" to "b3\n")
        val last: String = commit("later.txt" to "later\n")

        repeat(2) { assertEquals(RevertPush.Pushed, push(merge, "ade/revert-1")) }
        assertEquals(listOf("A\tlater.txt", "M\tb.txt"), changes(merge, "ade/revert-1").filter { "가" !in it && "added" !in it })
        assertEquals("old\n b3\n", "${show("ade/revert-1", "가 나.txt")} ${show("ade/revert-1", "b.txt")}")
        assertEquals(last, run("rev-parse", "ade/revert-1^").trim())
        assertEquals("되돌리기 ${BOT.name} ${BOT.email}", run("log", "-1", "--format=%s %an %ae", "ade/revert-1").trim())

        assertEquals(RevertPush.Pushed, push(squash, "ade/revert-2"))
        assertEquals(listOf("M\tb.txt"), changes(last, "ade/revert-2"))
        assertEquals("b2\n", show("ade/revert-2", "b.txt"))
    }

    @Test
    @DisplayName("그 뒤의 commit과 충돌하거나 이미 되돌렸으면 이유를 돌려주고 push하지 않는다")
    fun explains() {
        val change: String = commit("가 나.txt" to "new\n")
        commit("가 나.txt" to "newer\n")
        val conflict: RevertPush = push(change, "ade/revert-1")
        assertTrue(conflict is RevertPush.Failed && "`가 나.txt`" in conflict.reason, (conflict as? RevertPush.Failed)?.reason)

        assertEquals("git이 되돌린 내용을 계산하지 못했습니다.", (push("0".repeat(40), "ade/revert-1") as RevertPush.Failed).reason)

        commit("가 나.txt" to "old\n")
        assertEquals("이미 되돌려져 있습니다.", (push(change, "ade/revert-1") as RevertPush.Failed).reason)
        assertEquals("main", run("branch", "--format=%(refname:short)").trim())
    }

    private fun push(commit: String, branch: String): RevertPush = branches.push(SAMPLE, "main", commit, branch, "되돌리기\n\n본문")

    private fun commit(vararg files: Pair<String, String>): String {
        files.forEach { (name, content) -> origin.resolve(name).writeText(content) }
        run("add", ".")
        run(*AUTHOR, "commit", "--quiet", "-m", "change")
        return head()
    }

    private fun changes(from: String, to: String): List<String> = run("-c", "core.quotePath=false", "diff", "--name-status", from, to).lines().filter { it.isNotBlank() }.sorted()

    private fun show(branch: String, file: String): String = run("show", "$branch:$file")

    private fun head(): String = run("rev-parse", "HEAD").trim()

    private fun run(vararg arguments: String): String = git.run(origin, *arguments)

    companion object {
        private val AUTHOR: Array<String> = arrayOf("-c", "user.name=test", "-c", "user.email=test@example.com")
    }
}
