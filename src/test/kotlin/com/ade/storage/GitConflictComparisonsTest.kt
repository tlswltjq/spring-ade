package com.ade.storage

import com.ade.domain.ComparedChanges
import com.ade.domain.ComparedCommits
import com.ade.domain.ComparedText
import com.ade.domain.ComparisonFailedException
import com.ade.domain.ConflictKind
import com.ade.domain.ConflictedFile
import com.ade.domain.ConflictedRegion
import com.ade.domain.HiddenReason
import com.ade.domain.ResourceCredentials
import com.ade.domain.Task
import com.ade.domain.TaskId
import com.ade.domain.TaskStatus
import com.ade.domain.WorkspaceRoot
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.time.Instant
import kotlin.io.path.deleteExisting
import kotlin.io.path.writeBytes
import kotlin.io.path.writeText
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

// 임시 폴더의 git 저장소를 GitHub 대신 쓴다. PR의 branch는 task.branchName이다.
class GitConflictComparisonsTest(
    @param:TempDir private val temp: Path,
) {
    private val git = CommandLine("git", Duration.ofMinutes(1))
    private val origin: Path = temp.resolve("remote/octo/sample.git")
    private val comparisons = GitConflictComparisons(testClones(temp.resolve("remote").toUri().toString().trimEnd('/'), WorkspaceRoot(temp.resolve("ade"))), ResourceCredentials(mapOf("claude-main" to SECRET)))
    private val now: Instant = Instant.parse("2026-01-01T00:00:00Z")
    private val task = Task(TaskId("tsk_1"), "octo/sample", 1, null, null, null, "main", TaskStatus.PR_OPENED, false, null, "https://github.com/octo/sample/pull/7", now, now)

    @BeforeEach
    fun createOrigin() {
        Files.createDirectories(origin)
        run("init", "--quiet", "--initial-branch=main")
        commit("first", "README.md" to "# 이름\n\n## 쓰기\n실행한다\n\n가\n나\n다\n라\n마\n끝\n", "b.txt" to "b\n")
        run("branch", task.branchName)
    }

    @Test
    @DisplayName("둘 다 바꾼 줄을 공통 조상, 기준 branch, PR로 나눠 보여 주고, 그 뒤 들어온 commit을 PR 번호와 함께 찾는다")
    fun separatesBothSides() {
        commit("b만 바꾼다 (#4)", "b.txt" to "b2\n")
        val landed: String = commit("쓰는 법 (#5)", "README.md" to "# 이름\n\n## 쓰기\n./run\n\n가\n나\n다\n라\n마\n끝\n")
        onPullRequest { commit("work", "README.md" to "# 이름\n\n## 쓰기\nmake run\n\n가\n나\n다\n라\n마\n새 끝\n") }

        val changes: ComparedChanges = compare()

        val file: ConflictedFile = changes.conflicts.single()
        val region: ConflictedRegion = file.regions.single()
        assertEquals("README.md BOTH_CHANGED", "${file.path} ${file.kind}")
        assertEquals(listOf("+./run", " 실행한다", "+make run"), listOf(region.base, region.ancestor, region.head).flatMap { marked(it) })
        // 부딪히지 않은 곳의 변경도 PR을 닫으면 사라진다.
        assertEquals(listOf("-끝", "+새 끝"), checkNotNull(file.patch).lines.filter { it.only }.map { it.text })
        assertEquals(listOf("쓰는 법 (#5) 5 $landed [README.md]"), changes.landed.map { "${it.title} ${it.pullRequest} ${it.commit} ${it.paths}" })
        assertEquals("1 1 false false", "${region.baseOnly} ${region.headOnly} ${region.contained} ${changes.contained}")
        assertEquals(emptyList<String>(), changes.others.map { it.path })
    }

    @Test
    @DisplayName("PR의 글이 기준 branch에 이미 있고 다른 설명도 더 있으면 PR의 변경이 모두 들어 있다고 본다")
    fun noticesContainedPullRequest() {
        onPullRequest { commit("work", "README.md" to INTRO.format("소개다\n")) }
        run("checkout", "--quiet", "-b", "other")
        commit("other", "README.md" to INTRO.format("소개다\n더 자세한 설명이다\n"))
        run("checkout", "--quiet", "main")
        run(*AUTHOR, "merge", "--quiet", "--no-ff", "-m", "Merge pull request #8 from octo/other\n\n소개를 넣는다", "other")

        val changes: ComparedChanges = compare()

        assertTrue(changes.contained)
        val region: ConflictedRegion = changes.conflicts.single().regions.single()
        assertEquals(listOf(" 소개다", "+더 자세한 설명이다"), marked(region.base).filter { it.isNotBlank() })
        assertEquals(listOf(" 소개다"), marked(region.head).filter { it.isNotBlank() })
        assertEquals(listOf("소개를 넣는다 8"), changes.landed.map { "${it.title} ${it.pullRequest}" })
    }

    @Test
    @DisplayName("PR에만 있는 다른 파일이 있으면 모두 들어 있다고 하지 않고 그 변경을 보여 준다. 이미 들어 있는 파일은 빼고, 섞인 인증 정보는 가린다")
    fun findsOtherFiles() {
        onPullRequest { commit("work", "README.md" to INTRO.format("소개다\n"), "새 문서.md" to "설명 $SECRET\n", "b.txt" to "same\n") }
        commit("other", "README.md" to INTRO.format("소개다\n더\n"), "b.txt" to "same\n")

        val changes: ComparedChanges = compare()

        assertTrue(changes.conflicts.single().contained)
        assertFalse(changes.contained)
        assertEquals(listOf("새 문서.md ADDED [+설명 ***]"), changes.others.map { file -> "${file.path} ${file.change} ${checkNotNull(file.patch).lines.filter { it.only }.map { it.text }}" })
    }

    @Test
    @DisplayName("PR이 줄을 지웠거나 순서를 바꿨으면 기준 branch에 그대로 남은 것을 이미 들어 있다고 하지 않는다")
    fun noticesRemovedLines() {
        onPullRequest { commit("work", "b.txt" to "1\n2\n") }
        run("checkout", "--quiet", "main")
        commit("other", "b.txt" to "1\nb\n2\n")
        assertFalse(compare().contained)
    }

    @Test
    @DisplayName("지운 파일, binary, 큰 파일은 무엇인지 말하고, 많은 줄은 자르고 얼마나 잘랐는지 적는다")
    fun explainsWhatIsNotShown() {
        val long: (String) -> String = { side -> (1..300).joinToString("") { "$side $it\n" } }
        commit("more", "gone.txt" to "1\n", "left.txt" to "1\n", "image.png" to "\u0000old", "big.txt" to "x".repeat(2_000_000), "long.txt" to "l\n")
        run("branch", "-f", task.branchName)
        onPullRequest {
            origin.resolve("gone.txt").deleteExisting()
            commit("work", "left.txt" to "2\n", "image.png" to "\u0000pr", "big.txt" to "y".repeat(2_000_000), "long.txt" to long("p"))
        }
        origin.resolve("left.txt").deleteExisting()
        commit("other", "gone.txt" to "2\n", "image.png" to "\u0000main", "big.txt" to "z".repeat(2_000_000), "long.txt" to long("m"))

        val changes: ComparedChanges = compare()

        val files: Map<String, ConflictedFile> = changes.conflicts.associateBy { it.path }
        assertEquals(ConflictKind.DELETED_IN_PULL_REQUEST to listOf("-1", "+2"), files.getValue("gone.txt").let { file -> file.kind to file.patch?.lines?.filter { it.only }?.map { it.text } })
        assertEquals(ConflictKind.DELETED_IN_BASE to listOf("-1", "+2"), files.getValue("left.txt").let { file -> file.kind to file.patch?.lines?.filter { it.only }?.map { it.text } })
        assertEquals(listOf(HiddenReason.BINARY, HiddenReason.TOO_BIG, null), listOf("image.png", "big.txt", "long.txt").map { files.getValue(it).hidden })
        assertEquals("120 180 300", files.getValue("long.txt").regions.single().let { "${it.head.lines.size} ${it.head.omittedLines} ${it.headOnly}" })
        assertFalse(changes.contained)
    }

    @Test
    @DisplayName("이름을 바꾼 파일의 충돌은 PR의 변경이 모두 들어 있어도 이름이 남아 있다고 본다")
    fun noticesRename() {
        onPullRequest {
            run("mv", "README.md", "GUIDE.md")
            commit("work", "GUIDE.md" to INTRO.format("소개다\n"))
        }
        commit("other", "README.md" to INTRO.format("소개다\n더\n"))

        val changes: ComparedChanges = compare()

        assertEquals("GUIDE.md true false", "${changes.conflicts.single().path} ${changes.conflicts.single().contained} ${changes.contained}")
    }

    @Test
    @DisplayName("PR의 branch가 없으면 까닭을 말한다. 원격과 작업 공간에는 아무것도 쓰지 않는다")
    fun explainsMissingBranch() {
        val before: String = run("for-each-ref")
        val commits: ComparedCommits = comparisons.readCommits(task)
        assertEquals(run("rev-parse", "main").trim(), commits.base)
        assertNull(comparisons.compare(task, commits).conflicts.firstOrNull())
        assertEquals(before, run("for-each-ref"))
        assertFalse(Files.exists(temp.resolve("ade/tasks")))

        run("branch", "-D", task.branchName)
        assertEquals("GitHub에 PR의 branch(ade/task-tsk_1)가 없습니다.", assertThrows(ComparisonFailedException::class.java) { comparisons.readCommits(task) }.reason)
    }

    private fun compare(): ComparedChanges = comparisons.compare(task, comparisons.readCommits(task))

    private fun marked(text: ComparedText): List<String> = text.lines.map { "${if (it.only) "+" else " "}${it.text}" }

    private fun onPullRequest(work: () -> Unit) {
        run("checkout", "--quiet", task.branchName)
        work()
        run("checkout", "--quiet", "main")
    }

    private fun commit(message: String, vararg files: Pair<String, String>): String {
        files.forEach { (name, content) -> if ('\u0000' in content) origin.resolve(name).writeBytes(content.toByteArray()) else origin.resolve(name).writeText(content) }
        run("add", "--all", ".")
        run(*AUTHOR, "commit", "--quiet", "-m", message)
        return run("rev-parse", "HEAD").trim()
    }

    private fun run(vararg arguments: String): String = git.run(origin, *arguments)

    companion object {
        private val AUTHOR: Array<String> = arrayOf("-c", "user.name=test", "-c", "user.email=test@example.com")
        private const val INTRO = "# 이름\n\n%s\n## 쓰기\n실행한다\n\n가\n나\n다\n라\n마\n끝\n"
        private const val SECRET = "sk-ant-oat01-0123456789abcdefghij"
    }
}
