package com.ade.storage

import com.ade.domain.TaskPreparationException
import com.ade.domain.VerificationId
import com.ade.domain.VerificationWorkspace
import com.ade.domain.WorkspaceRoot
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.time.Duration
import kotlin.io.path.exists
import kotlin.io.path.readText
import kotlin.io.path.writeText
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

// 임시 폴더의 git 저장소를 GitHub 대신 쓴다.
class GitVerificationWorkspacesTest(
    @param:TempDir private val temp: Path,
) {
    init {
        // 저장소를 만들고 그 clone에 작업 하나를 준비해 둔다.
        createTestWorkspace(temp, mapOf("src/a.txt" to "first\n"))
    }

    private val git = CommandLine("git", Duration.ofMinutes(1))
    private val origin: Path = temp.resolve("remote/octo/sample.git")
    private val root = WorkspaceRoot(temp.resolve("ade"))
    private val workspaces = GitVerificationWorkspaces(testClones(temp.resolve("remote").toUri().toString().trimEnd('/'), root), root)

    @Test
    @DisplayName("기준 branch의 최신 commit을 새로 꺼내고, container에는 그 commit만 든 git을 보여 준다")
    fun checksOutBase() {
        val first: VerificationWorkspace = workspaces.prepare(VerificationId("ver_1"), SAMPLE, "main")
        first.workspace.directory.resolve("leftover").writeText("앞의 확인이 남긴 것")
        origin.resolve("src/a.txt").writeText("second\n")
        git.run(origin, "-c", "user.name=test", "-c", "user.email=test@example.com", "commit", "--quiet", "--all", "-m", "second")

        // 앞의 확인은 끊겨서 지우지 못했다.
        val second: VerificationWorkspace = workspaces.prepare(VerificationId("ver_2"), SAMPLE, "main")

        assertEquals(git.run(origin, "rev-parse", "main").trim(), second.baseCommit)
        assertEquals("second\n", second.workspace.directory.resolve("src/a.txt").readText())
        assertFalse(first.workspace.directory.exists())
        val inContainer: Array<String> = arrayOf("--git-dir=${second.workspace.gitDirectory}", "--work-tree=${second.workspace.directory}")
        assertEquals("", git.run(temp, *inContainer, "status", "--porcelain"))
        assertEquals("1 main", "${git.run(temp, *inContainer, "rev-list", "--all", "--count").trim()} ${git.run(temp, *inContainer, "branch", "--format=%(refname:short)").trim()}")
        assertFalse(temp.toString() in second.workspace.gitDirectory.resolve("config").readText())
    }

    @Test
    @DisplayName("지우면 clone에 기록이 남지 않고, 작업의 작업 공간은 그대로다. branch가 없으면 만들지 않는다")
    fun removes() {
        val id = VerificationId("ver_1")
        val prepared: VerificationWorkspace = workspaces.prepare(id, SAMPLE, "main")
        // 저장소의 명령이 쓰기 권한이 없는 폴더를 남겼다.
        val locked: Path = Files.createDirectories(prepared.workspace.directory.resolve("cache/module"))
        locked.resolve("a.txt").writeText("a")
        Files.setPosixFilePermissions(locked, PosixFilePermissions.fromString("r-xr-xr-x"))
        workspaces.remove(id, SAMPLE)

        assertFalse(prepared.workspace.directory.exists() || prepared.workspace.gitDirectory.exists())
        val worktrees: List<String> = git.run(testClones("", root).path(SAMPLE), "worktree", "list", "--porcelain").lines().filter { it.startsWith("worktree ") }
        assertEquals(emptyList<String>(), worktrees.filter { "verifications" in it })
        assertEquals(1, worktrees.count { "tsk_1" in it }, worktrees.toString())
        assertThrows(TaskPreparationException::class.java) { workspaces.prepare(id, SAMPLE, "gone") }
        assertFalse(Files.exists(root.path.resolve("verifications/ver_1")))
    }
}
