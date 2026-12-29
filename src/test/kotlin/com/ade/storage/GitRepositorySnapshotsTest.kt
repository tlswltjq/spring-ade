package com.ade.storage

import com.ade.domain.AnalysisTools
import com.ade.domain.Issue
import com.ade.domain.IssueReader
import com.ade.domain.RepositoryRef
import com.ade.domain.RepositorySnapshot
import com.ade.domain.TargetRepository
import com.ade.domain.TaskId
import com.ade.domain.TaskPreparationException
import com.ade.domain.ToolCall
import com.ade.domain.WorkspaceRoot
import com.ade.domain.findEvidence
import com.ade.testRuntime
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import kotlin.io.path.writeText
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTimeoutPreemptively
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import tools.jackson.databind.json.JsonMapper

// 임시 폴더의 git 저장소를 GitHub 대신 쓴다. 분석의 도구가 실제 git으로 읽는 것까지 본다.
class GitRepositorySnapshotsTest(
    @param:TempDir private val temp: Path,
) {
    private val git = CommandLine("git", Duration.ofMinutes(1))
    private val json: JsonMapper = JsonMapper.builder().build()
    private val origin: Path = temp.resolve("remote/octo/sample.git")
    private val clones: GitClones = testClones(temp.resolve("remote").toUri().toString().trimEnd('/'), WorkspaceRoot(temp.resolve("ade")))
    private val snapshots = GitRepositorySnapshots(clones)
    private val tools = AnalysisTools(
        snapshots,
        object : IssueReader {
            override fun find(repository: RepositoryRef, number: Int, task: TaskId?): Issue? = null
        },
        json,
    )

    @BeforeEach
    fun createOrigin() {
        Files.createDirectories(origin)
        git.run(origin, "init", "--quiet", "--initial-branch=main")
        write("README.md", "첫 줄\n둘째 줄\n")
        write("src/한글 폴더/가 나.txt", "앞\n찾을 글자\n")
        write("src/App.kt", "fun main() {}\n")
        commit()
    }

    @Test
    @DisplayName("기준 branch의 최신 commit을 받고, branch가 움직이거나 덮어써져도 먼저 받은 commit을 그대로 읽는다")
    fun readsTakenCommit() {
        val first: RepositorySnapshot = take()
        assertEquals("octo/sample", first.repository.name)
        assertEquals(git.run(origin, "rev-parse", "main").trim(), first.commit)

        write("README.md", "바뀐 내용\n")
        commit("--amend")
        val second: RepositorySnapshot = take()

        assertEquals("1\t첫 줄\n2\t둘째 줄", call(first, "read_file", "path" to "README.md"))
        assertEquals("1\t바뀐 내용", call(second, "read_file", "path" to "README.md"))
        assertEquals("(찾은 것이 없다.)", call(first, "search_text", "text" to "바뀐"))
    }

    @Test
    @DisplayName("기준 branch나 저장소가 없으면 이유를 담아 거절한다. 이유에 경로를 넣지 않는다")
    fun rejectsMissingBase() {
        listOf(repository(base = "gone"), repository(name = "octo/gone")).forEach {
            val e: TaskPreparationException = assertThrows(TaskPreparationException::class.java) { snapshots.take(it) }
            assertEquals("저장소에서 기준 브랜치(${it.baseBranch})를 받지 못했습니다.", e.reason)
        }
    }

    @Test
    @DisplayName("근거는 commit에 있는 보통의 파일과 있는 줄만이다. commit하지 않은 파일이나 link, 밖을 가리키는 경로는 아니다")
    fun findsEvidence() {
        Files.createSymbolicLink(origin.resolve("link.kt"), Path.of("src/App.kt"))
        Files.createSymbolicLink(origin.resolve("outside"), Path.of("/etc"))
        write(".gitignore", "build/\n")
        commit()
        write("build/ok.txt", "통과했다\n")
        write("untracked.kt", "있다\n")
        val snapshot: RepositorySnapshot = take()

        mapOf(
            "README.md" to "README.md", "`README.md:2` 둘째 줄이 있다" to "README.md", "README.md:1-2: 두 줄" to "README.md", "src/한글 폴더/가 나.txt:2 찾는다" to "src/한글 폴더/가 나.txt", "src/App.kt:1," to "src/App.kt",
            "./README.md:2 있다" to "README.md", "/workspace/src/App.kt:1 있다" to "src/App.kt", "README.md:2에서 확인한다" to "README.md", "README.md#L2 있다" to "README.md", "README.md:L1-L2" to "README.md", "README.md:2. 있다" to "README.md", "**README.md:2** 있다" to "README.md", "`./README.md`" to "README.md",
            "README.md:3에서 확인한다" to null, "README.md#L3" to null, "README.md:L0" to null, "**README.md:3**" to null, "README.md:12345678" to null, "/workspace/../README.md" to null, "/workspace/none.md:1" to null, "././README.md" to null, "/workspace" to null, "./src" to null,
            "README.md:3" to null, "README.md:0" to null, "src" to null, "link.kt:1" to null, "outside/passwd" to null, "/etc/passwd" to null, "../sample.git/README.md" to null,
            "src/../README.md" to null, "build/ok.txt" to null, "untracked.kt" to null, ":(glob)**" to null, "--help" to null, "" to null, "잘 된다" to null,
        ).forEach { (evidence, path) -> assertEquals(path, snapshots.findEvidence(snapshot, evidence)?.path, evidence) }
    }

    @Test
    @DisplayName("작업이 같은 저장소의 lock을 잡고 있어도 읽는다")
    fun readsWhileCloneIsLocked() {
        val snapshot: RepositorySnapshot = take()
        val locked = CountDownLatch(1)
        val done = CountDownLatch(1)
        Executors.newSingleThreadExecutor().use { executor ->
            executor.submit {
                clones.locking(RepositoryRef("octo/sample")) {
                    locked.countDown()
                    done.await()
                }
            }
            try {
                locked.await()
                assertTimeoutPreemptively(Duration.ofSeconds(30)) {
                    assertEquals("1\t첫 줄\n2\t둘째 줄", call(snapshot, "read_file", "path" to "README.md"))
                    assertEquals("README.md\nsrc/", call(snapshot, "list_files"))
                    assertEquals("README.md:1: 첫 줄", call(snapshot, "search_text", "text" to "첫"))
                }
            } finally {
                done.countDown()
            }
        }
    }

    @Test
    @DisplayName("저장소 밖을 가리키거나 모양이 이상한 경로는 거절한다")
    fun rejectsUnsafePaths() {
        // clone의 옆에 진짜로 있는 파일이다.
        val outside: Path = temp.resolve("ade/repos/octo/secret.txt").apply { Files.createDirectories(parent) }.apply { writeText("비밀") }
        val snapshot: RepositorySnapshot = take()

        listOf(
            "../secret.txt", "src/../README.md", "..", ".", "./README.md", "$outside", "/README.md", "src//App.kt", "//", "README.md/",
            "src\\App.kt", "src/App.kt\nREADME.md", "README.md\u0000", "", "a".repeat(5000),
        ).forEach { path ->
            assertFalse(snapshots.isFile(snapshot, path), path)
            assertUnsafe(call(snapshot, "read_file", "path" to path))
        }
        assertError("절대 경로", call(snapshot, "read_file", "path" to "/README.md"))
        listOf("..", ".", "/", "src/..", "src//", "$temp").forEach { directory ->
            assertUnsafe(call(snapshot, "list_files", "directory" to directory))
            assertUnsafe(call(snapshot, "search_text", "text" to "main", "directory" to directory))
        }
    }

    @Test
    @DisplayName("symbolic link와 submodule은 그 자체도, 그 아래도 읽지 않고 이유를 알려 준다")
    fun rejectsLinksAndSubmodules() {
        val outside: Path = Files.createDirectories(temp.resolve("outside")).apply { resolve("secret.txt").writeText("찾을 글자") }
        write("link.md", "README.md", mode = SYMBOLIC_LINK)
        write("linked", "src", mode = SYMBOLIC_LINK)
        write("src/outside", "$outside", mode = SYMBOLIC_LINK)
        // 가리키는 commit이 이 저장소에 있어도 읽지 않는다.
        addToIndex("module", SUBMODULE, git.run(origin, "rev-parse", "HEAD").trim())
        commit()
        val snapshot: RepositorySnapshot = take()

        assertTrue(snapshots.isFile(snapshot, "README.md"))
        listOf("link.md", "linked", "linked/App.kt", "src/outside", "src/outside/secret.txt").forEach {
            assertFalse(snapshots.isFile(snapshot, it), it)
            assertError("symbolic link", call(snapshot, "read_file", "path" to it))
        }
        listOf("module", "module/README.md").forEach {
            assertFalse(snapshots.isFile(snapshot, it), it)
            assertError("submodule", call(snapshot, "read_file", "path" to it))
        }
        mapOf("linked" to "symbolic link", "src/outside" to "symbolic link", "module" to "submodule").forEach { (directory, reason) ->
            assertError(reason, call(snapshot, "list_files", "directory" to directory))
            assertError(reason, call(snapshot, "search_text", "text" to "글자", "directory" to directory))
        }
        assertEquals(
            listOf("README.md", "link.md (symbolic link라 읽을 수 없다)", "linked (symbolic link라 읽을 수 없다)", "module (submodule이라 읽을 수 없다)", "src/"),
            call(snapshot, "list_files").lines(),
        )
        assertEquals("src/한글 폴더/가 나.txt:2: 찾을 글자", call(snapshot, "search_text", "text" to "찾을 글자"))
    }

    @Test
    @DisplayName("git에서 특별한 뜻이 있는 이름과 글자를 그대로 다룬다")
    fun treatsGitSyntaxLiterally() {
        listOf("*", ":(glob)**", ":/App.kt", "--help", "-e", "README.md^{}", "[a]").forEach {
            assertError("없는 경로", call(take(), "read_file", "path" to "src/$it"))
        }
        assertError("없는 경로", call(take(), "read_file", "path" to "*.md"))
        assertError("없는 경로", call(take(), "list_files", "directory" to ":(top)src"))

        write(":(glob)*/--help", "-e .* \\d\n")
        write("-r/a", "ab\n")
        commit()
        val snapshot: RepositorySnapshot = take()

        assertEquals("1\t-e .* \\d", call(snapshot, "read_file", "path" to ":(glob)*/--help"))
        assertEquals("-r/a", call(snapshot, "list_files", "directory" to "-r"))
        assertEquals(":(glob)*/--help:1: -e .* \\d", call(snapshot, "search_text", "text" to ".*", "directory" to ":(glob)*"))
        assertEquals("(찾은 것이 없다.)", call(snapshot, "search_text", "text" to ".*", "directory" to "-r"))
        assertEquals(":(glob)*/--help:1: -e .* \\d", call(snapshot, "search_text", "text" to "-e"))
    }

    @Test
    @DisplayName("한글과 공백이 든 이름을 찾고, 목록에 나온 경로를 그대로 다시 쓸 수 있다")
    fun handlesKoreanNames() {
        val snapshot: RepositorySnapshot = take()

        assertEquals("src/App.kt\nsrc/한글 폴더/", call(snapshot, "list_files", "directory" to "src/"))
        assertEquals("src/한글 폴더/가 나.txt", call(snapshot, "list_files", "directory" to "src/한글 폴더/"))
        assertEquals("README.md\nsrc/App.kt\nsrc/한글 폴더/가 나.txt", call(snapshot, "list_files", "recursive" to true))
        assertEquals("1\t앞\n2\t찾을 글자", call(snapshot, "read_file", "path" to "src/한글 폴더/가 나.txt"))
        assertEquals("src/한글 폴더/가 나.txt:2: 찾을 글자", call(snapshot, "search_text", "text" to "찾을", "directory" to "src/한글 폴더"))
    }

    @Test
    @DisplayName("큰 파일과 binary 파일은 읽지 않는다. 폴더와 없는 파일, 파일의 아래도 이유를 알려 준다")
    fun refusesUnreadableFiles() {
        write("big.txt", "가나다\n".repeat(200_000))
        write("empty.txt", "")
        write("image.png", "PNG\u0000찾을 글자")
        commit()
        val snapshot: RepositorySnapshot = take()

        assertError("너무 커서", call(snapshot, "read_file", "path" to "big.txt"))
        assertError("binary", call(snapshot, "read_file", "path" to "image.png"))
        assertError("폴더다", call(snapshot, "read_file", "path" to "src"))
        assertError("없는 경로", call(snapshot, "read_file", "path" to "src/none/App.kt"))
        assertError("폴더가 아니라 파일", call(snapshot, "read_file", "path" to "src/App.kt/none/x"))
        assertError("폴더가 아니라 파일", call(snapshot, "list_files", "directory" to "src/App.kt"))
        assertEquals("(빈 파일이다.)", call(snapshot, "read_file", "path" to "empty.txt"))
        assertEquals("src/한글 폴더/가 나.txt:2: 찾을 글자", call(snapshot, "search_text", "text" to "찾을 글자"))
    }

    @Test
    @DisplayName("찾은 줄의 수와 길이에 상한이 있다. 출력이 아주 커도 앞부분만 읽는다. 이 컴퓨터의 설정에 흔들리지 않는다")
    fun boundsSearch() {
        write("many.txt", "needle\n".repeat(150))
        write("long/min.js", "${"x".repeat(5000)}needle${"y".repeat(5000)}\n")
        write("z-huge/data.txt", "needle${"z".repeat(6_000_000)}\nneedle\n")
        commit()
        val snapshot: RepositorySnapshot = take()
        listOf("grep.column" to "true", "color.ui" to "always", "grep.patternType" to "perl", "submodule.recurse" to "true")
            .forEach { (key, value) -> git.run(temp.resolve("ade/repos/octo/sample"), "config", key, value) }

        val many: List<String> = call(snapshot, "search_text", "text" to "needle").lines()
        assertEquals(101, many.size)
        assertTrue(many.last().contains("여기까지만"))

        val long: String = call(snapshot, "search_text", "text" to "needle", "directory" to "long")
        assertTrue(long.startsWith("long/min.js:1: xx") && long.contains("needley") && long.length < 400, long)

        val huge: String = call(snapshot, "search_text", "text" to "needle", "directory" to "z-huge")
        assertTrue(huge.startsWith("z-huge/data.txt:1: needlez") && huge.contains("여기까지만") && huge.length < 500, huge)
    }

    @Test
    @DisplayName("git이 실패하면 찾은 것이 없다고 하지 않고 예외를 던진다")
    fun reportsGitFailure() {
        take()
        // 나중에 조금 받은 것은 clone에 파일 하나씩으로 남는다. 폴더의 목록은 두고 파일의 내용만 지운다.
        write("README.md", "바뀐 내용\n")
        commit()
        val snapshot: RepositorySnapshot = take()
        val id: String = git.run(origin, "rev-parse", "HEAD:README.md").trim()
        Files.delete(temp.resolve("ade/repos/octo/sample/.git/objects/${id.take(2)}/${id.drop(2)}"))
        assertThrows(IllegalStateException::class.java) { call(snapshot, "search_text", "text" to "없는 글자") }
    }

    // git에 없는 경로라서가 아니라 모양을 보고 거절했다.
    private fun assertUnsafe(result: String) {
        assertError("경로", result)
        assertFalse(result.contains("없는 경로"), result)
    }

    private fun assertError(reason: String, result: String) {
        assertTrue(result.startsWith("오류: ") && result.contains(reason), result)
        assertFalse(result.contains("$temp/ade"), result)
    }

    private fun call(snapshot: RepositorySnapshot, name: String, vararg arguments: Pair<String, Any>): String =
        tools.execute(ToolCall("call-1", name, json.writeValueAsString(arguments.toMap())), snapshot)

    private fun take(): RepositorySnapshot = snapshots.take(repository())

    private fun repository(name: String = "octo/sample", base: String = "main") = TargetRepository(name, base, testRuntime(), emptyList())

    // Java로 파일을 만들지 않고 index에 바로 넣는다. 한글 이름을 locale과 상관없이 쓸 수 있다.
    private fun write(path: String, content: String, mode: String = "100644") {
        addToIndex(path, mode, git.run(origin, "hash-object", "-w", "--stdin", input = content).trim())
    }

    private fun addToIndex(path: String, mode: String, id: String) {
        git.run(origin, "update-index", "-z", "--index-info", input = "$mode $id\t$path\u0000")
    }

    private fun commit(vararg options: String) {
        git.run(origin, *AUTHOR, "commit", "--quiet", "-m", "commit", *options)
    }

    companion object {
        private val AUTHOR: Array<String> = arrayOf("-c", "user.name=test", "-c", "user.email=test@example.com")
        private const val SYMBOLIC_LINK = "120000"
        private const val SUBMODULE = "160000"
    }
}
