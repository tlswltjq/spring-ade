package com.ade.storage

import com.ade.domain.ChangeRejectedException
import com.ade.domain.CollectedChanges
import com.ade.domain.CommitAuthor
import com.ade.domain.FixCause
import com.ade.domain.FixDroppedException
import com.ade.domain.GitHubUnavailableException
import com.ade.domain.MergeConflict
import com.ade.domain.ResourceCredentials
import com.ade.domain.Task
import com.ade.domain.TaskFix
import com.ade.domain.TaskId
import com.ade.domain.TaskKind
import com.ade.domain.TaskPreparationException
import com.ade.domain.TaskStatus
import com.ade.domain.Workspace
import com.ade.domain.WorkspaceRoot
import com.sun.net.httpserver.HttpServer
import java.io.RandomAccessFile
import java.net.InetSocketAddress
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.time.Instant
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import kotlin.io.path.createParentDirectories
import kotlin.io.path.exists
import kotlin.io.path.readText
import kotlin.io.path.writeBytes
import kotlin.io.path.writeText
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.springframework.util.FileSystemUtils

// 임시 폴더의 git 저장소를 GitHub 대신 쓴다.
class GitWorkspaceManagerTest(
    @param:TempDir private val temp: Path,
) {
    private val git = CommandLine("git", Duration.ofMinutes(1))
    private val origin: Path = temp.resolve("remote/octo/sample.git")
    private val clone: Path = temp.resolve("ade/repos/octo/sample")
    private val authors = BotAuthors()

    private val manager = GitWorkspaceManager(
        testClones(temp.resolve("remote").toUri().toString().trimEnd('/'), WorkspaceRoot(temp.resolve("ade"))),
        ResourceCredentials(mapOf("a" to "other-secret", "b" to "agent-secret")),
        authors,
        WorkspaceRoot(temp.resolve("ade")),
    )

    @BeforeEach
    fun createOrigin() {
        Files.createDirectories(origin)
        git.run(origin, "init", "--initial-branch=main")
        commit("main의 내용")
        git.run(origin, "checkout", "-b", "develop")
        commit("develop의 내용")
    }

    @Test
    @DisplayName("같은 저장소의 작업 여럿이 함께 받고, push하고, 지워도 서로 실패하지 않는다")
    fun worksConcurrentlyOnOneClone() {
        val barrier = CyclicBarrier(8)
        Executors.newFixedThreadPool(8).use { executor ->
            (1..8).map { number ->
                executor.submit {
                    val task: Task = task("tsk_$number")
                    barrier.await()
                    repeat(3) { round ->
                        manager.prepare(task).directory.resolve("file.txt").writeText("$number $round")
                        assertNotNull(manager.push(task, "commit"))
                        manager.remove(task)
                    }
                }
            }.forEach { it.get() }
        }

        (1..8).forEach { assertEquals("$it 2", git.run(origin, "show", "ade/task-tsk_$it:file.txt")) }
        assertEquals(emptyList<TaskId>(), manager.findAll())
    }

    @Test
    @DisplayName("기준 branch의 최신 commit에서 작업의 branch를 따고, 파일이 있는 작업 공간을 만든다")
    fun preparesFromLatestBase() {
        val first: Workspace = manager.prepare(task("tsk_1"))
        assertEquals("develop의 내용", first.directory.resolve("file.txt").readText())
        assertEquals("ade/task-tsk_1", first.branch)
        assertEquals("ade/task-tsk_1", git.run(first.directory, "branch", "--show-current").trim())

        commit("그 뒤에 바뀐 내용")
        val second: Workspace = manager.prepare(task("tsk_2"))

        assertEquals("그 뒤에 바뀐 내용", second.directory.resolve("file.txt").readText())
        // 먼저 만든 작업 공간은 그대로다.
        assertEquals("develop의 내용", first.directory.resolve("file.txt").readText())
    }

    @Test
    @DisplayName("작업 공간이 시작한 commit은 그 뒤에 기준 branch가 바뀌거나 agent가 .git을 바꿔도 그대로다")
    fun remembersStartCommit() {
        val started: String = git.run(origin, "rev-parse", "develop").trim()
        val task: Task = task("tsk_1")
        val workspace: Workspace = manager.prepare(task)
        commit("그 뒤에 바뀐 내용")
        workspace.directory.resolve(".git").writeText("gitdir: /tmp/elsewhere")

        assertEquals(started, manager.startCommit(task))
    }

    @Test
    @DisplayName("agent에게 보여 줄 git 저장소에는 시작한 commit만 있고, 고친 파일이 diff에 나온다")
    fun createsSeparateGitForAgent() {
        commit("하나 더")
        manager.prepare(task("tsk_other"))
        val workspace: Workspace = manager.prepare(task("tsk_1"))
        fun agentGit(vararg arguments: String): String =
            git.run(workspace.directory, "--git-dir=${workspace.gitDirectory}", "--work-tree=${workspace.directory}", *arguments)

        assertEquals("", agentGit("status", "--porcelain"))
        workspace.directory.resolve("file.txt").writeText("고친 내용")
        assertEquals(" M file.txt\n", agentGit("status", "--porcelain"))
        assertTrue(agentGit("diff").contains("+고친 내용"))
        assertEquals("ade/task-tsk_1", agentGit("branch", "--show-current").trim())
        assertEquals("ade/task-tsk_1", agentGit("for-each-ref", "--format=%(refname:short)").trim())
        assertEquals("1", agentGit("rev-list", "--count", "--all").trim())
        assertEquals("", agentGit("remote"))
        // 이 컴퓨터의 경로가 남으면 container 안에서 git이 되지 않는다.
        assertFalse(workspace.gitDirectory.resolve("config").readText().contains(temp.toString()))
    }

    @Test
    @DisplayName("같은 작업을 다시 준비하면 남은 것을 치우고 새로 만든다. .git이 망가져 있어도 된다")
    fun preparesAgain() {
        val first: Workspace = manager.prepare(task("tsk_1"))
        first.directory.resolve("file.txt").writeText("하다 만 내용")
        first.directory.resolve("new.txt").writeText("새 파일")
        first.directory.resolve(".git").writeText("gitdir: /nowhere")

        val second: Workspace = manager.prepare(task("tsk_1"))

        assertEquals("develop의 내용", second.directory.resolve("file.txt").readText())
        assertFalse(second.directory.resolve("new.txt").exists())
        assertEquals("", git.run(second.directory, "status", "--porcelain"))
    }

    @Test
    @DisplayName("고친 것을 이어받으면 바뀐 파일이 그대로 있고 agent의 git 저장소만 새로 만든다. 기준 branch가 바뀌었으면 처음부터 만든다")
    fun keepsChanges() {
        val task: Task = task("tsk_1")
        val first: Workspace = manager.prepare(task)
        first.directory.resolve("file.txt").writeText("고친 내용")
        first.directory.resolve("new.txt").writeText("새 파일")
        // agent가 자기의 git 저장소를 바꿨다.
        first.gitDirectory.resolve("HEAD").writeText("망가졌다")

        val second: Workspace = manager.prepare(task, keepChanges = true)

        assertEquals("고친 내용", second.directory.resolve("file.txt").readText())
        assertEquals(" M file.txt\n?? new.txt\n", git.run(second.directory, "--git-dir=${second.gitDirectory}", "--work-tree=${second.directory}", "status", "--porcelain"))
        assertNotNull(manager.push(task, "메시지"))
        assertEquals("file.txt\nnew.txt", git.run(origin, "diff", "--name-only", "develop", task.branchName).trim())

        commit("develop이 앞서갔다")
        val moved: Workspace = manager.prepare(task, keepChanges = true)
        assertEquals("develop이 앞서갔다", moved.directory.resolve("file.txt").readText())
        assertFalse(moved.directory.resolve("new.txt").exists())
        // 남은 것이 없으면 새로 만든다.
        manager.remove(task)
        assertEquals("develop이 앞서갔다", manager.prepare(task, keepChanges = true).directory.resolve("file.txt").readText())
    }

    @Test
    @DisplayName("PR을 고치던 것도 이어받는다. PR에 commit이 더해졌으면 그만둔다")
    fun keepsChangesOfFix() {
        val task: Task = openPullRequest()
        val fix: TaskFix = fixOf(task)
        manager.prepare(task, fix).directory.resolve("file.txt").writeText("고쳤다")

        val kept: Workspace = manager.prepare(task, fix, keepChanges = true)
        assertEquals("고쳤다", kept.directory.resolve("file.txt").readText())
        assertEquals("file.txt", git.run(kept.directory, "--git-dir=${kept.gitDirectory}", "--work-tree=${kept.directory}", "diff", "--name-only", "pr-base", "HEAD").trim())

        commitTo(task.branchName, "person.txt", "사람의 commit")
        assertThrows(FixDroppedException::class.java) { manager.prepare(task, fix, keepChanges = true) }
    }

    @Test
    @DisplayName("사람의 답을 기다리는 사이에 기준 branch가 앞서갔어도, 이어 쓰라고 하면 시작한 commit에서 이어 고친다")
    fun keepsChangesOnMovedBase() {
        val task: Task = task("tsk_1")
        manager.prepare(task).directory.resolve("new.txt").writeText("새 파일")
        commit("develop이 앞서갔다")

        val kept: Workspace = manager.prepare(task, keepChanges = true, allowMovedBase = true)

        assertEquals("새 파일", kept.directory.resolve("new.txt").readText())
        assertEquals("?? new.txt\n", git.run(kept.directory, "--git-dir=${kept.gitDirectory}", "--work-tree=${kept.directory}", "status", "--porcelain"))
        assertNotNull(manager.push(task, "메시지"))
        // 앞서간 것을 되돌리지 않는다.
        assertEquals("new.txt", git.run(origin, "diff", "--name-only", "develop...${task.branchName}").trim())
    }

    @Test
    @DisplayName("충돌을 풀다 물었으면 기준 branch가 앞서갔어도 풀던 것을 이어받는다. PR에 commit이 더해졌으면 그만둔다")
    fun keepsConflictOnMovedBase() {
        val task: Task = openPullRequest()
        commit("develop에서 바꿨다")
        val fix: TaskFix = reviewOf(task)
        manager.prepare(task, fix).directory.resolve("file.txt").writeText("둘 다")
        commit("develop이 또 앞서갔다")

        val kept: Workspace = manager.prepare(task, fix, keepChanges = true, allowMovedBase = true)
        assertEquals("둘 다", kept.directory.resolve("file.txt").readText())
        assertTrue("Merge conflict in file.txt" in checkNotNull(manager.findConflict(task)).description)

        commitTo(task.branchName, "person.txt", "사람의 commit")
        assertThrows(FixDroppedException::class.java) { manager.prepare(task, fix, keepChanges = true, allowMovedBase = true) }
    }

    @Test
    @DisplayName("고친 것 말고는 되돌린다. 새로 생긴 파일과 폴더는 지우고, 바뀌거나 지워진 것은 되살린다")
    fun discardsChangesExcept() {
        listOf("*.txt", "gone.txt", "sub/deep.txt").forEach {
            Files.createDirectories(origin.resolve(it).parent)
            origin.resolve(it).writeText("원래")
        }
        Files.createSymbolicLink(origin.resolve("link"), Path.of("module"))
        commit("파일을 더한다")
        val task: Task = task("tsk_1")
        val directory: Path = manager.prepare(task).directory
        directory.resolve("file.txt").writeText("고친 내용")
        directory.resolve("new.txt").writeText("새 파일")
        Files.createDirectories(directory.resolve("module")).resolve("a.txt").writeText("새 폴더")
        Files.createDirectories(directory.resolve("module/deep")).resolve("b.txt").writeText("더 안쪽")
        // agent가 만든 git 저장소. 여기서 지우지 않아야 PR을 만들 때 까닭을 알려 주며 거절한다.
        git.run(Files.createDirectories(directory.resolve("nested")), "init", "--quiet")
        directory.resolve("nested/b.txt").writeText("저장소")
        val mine: List<String> = manager.changedFiles(task)
        manager.discardChangesExcept(task, mine)
        assertEquals(mine, manager.changedFiles(task))

        // 검증이 남긴 것.
        val outside: Path = Files.createDirectories(temp.resolve("outside")).resolve("keep.txt").apply { writeText("남을 파일") }
        directory.resolve("*.txt").writeText("바뀜")
        Files.delete(directory.resolve("gone.txt"))
        FileSystemUtils.deleteRecursively(directory.resolve("sub"))
        Files.createSymbolicLink(directory.resolve("sub"), outside.parent)
        directory.resolve("hs_err_pid1.log").writeText("crash")
        git.run(Files.createDirectories(directory.resolve("inner")), "init", "--quiet")
        directory.resolve("inner/a.txt").writeText("a")
        Files.createSymbolicLink(directory.resolve("latest.log"), Path.of("/nowhere/run1.log"))
        // 고친 파일이 있는 폴더와 그 안의 폴더를 git 저장소로 만들었다.
        git.run(directory.resolve("module/deep"), "init", "--quiet")
        git.run(directory.resolve("module"), "init", "--quiet")
        // 고친 폴더를 가리키는 link를 진짜 폴더로 바꾸었다. link를 되돌린 뒤에 지우면 고친 파일이 지워진다.
        Files.delete(directory.resolve("link"))
        Files.createDirectories(directory.resolve("link")).resolve("a.txt").writeText("복사한 것")
        // .gitignore를 지우면 그것이 빼던 파일이 나온다.
        Files.createDirectories(directory.resolve("cache")).resolve(".gitignore").writeText("*\n!.gitignore\n")
        directory.resolve("cache/x").writeText("x")

        manager.discardChangesExcept(task, mine)

        assertEquals(mine, manager.changedFiles(task))
        assertEquals("고친 내용", directory.resolve("file.txt").readText())
        assertEquals("새 폴더", directory.resolve("module/a.txt").readText())
        assertTrue(Files.isSymbolicLink(directory.resolve("link")))
        assertEquals("더 안쪽", directory.resolve("module/deep/b.txt").readText())
        assertEquals("저장소", directory.resolve("nested/b.txt").readText())
        listOf("*.txt", "gone.txt", "sub/deep.txt").forEach { assertEquals("원래", directory.resolve(it).readText()) }
        assertEquals("남을 파일", outside.readText())
    }

    @Test
    @DisplayName("다시 준비하면 git이 바뀌었다고 알려 주지 않는 것까지 commit 그대로가 된다")
    fun startsOver() {
        Files.createDirectories(origin.resolve("src")).resolve("A.kt").writeText("a")
        git.run(Files.createDirectories(origin.resolve("module")), "init", "--quiet")
        git.run(origin.resolve("module"), "-c", "user.name=test", "-c", "user.email=test@example.com", "commit", "--quiet", "--allow-empty", "-m", "m")
        commit("파일을 더한다")
        val task: Task = task("tsk_1")
        val directory: Path = manager.prepare(task).directory
        // 원래 있던 폴더를 git 저장소로 만들면 거기서 부른 git이 이 설정의 명령을 실행한다.
        git.run(directory.resolve("src"), "init", "--quiet")
        git.run(directory.resolve("src"), "config", "diff.external", "touch /tmp/ran")
        directory.resolve("module/CLAUDE.md").writeText("지어낸 지시")
        Files.createDirectories(directory.resolve("empty/deep"))
        assertEquals(emptyList<String>(), manager.changedFiles(task))

        manager.prepare(task)

        listOf("src/.git", "module/CLAUDE.md", "empty").forEach { assertFalse(directory.resolve(it).exists(), it) }
        assertEquals("a", directory.resolve("src/A.kt").readText())
    }

    @Test
    @DisplayName("바뀐 파일을 모두 찾는다. .gitignore가 빼는 파일은 빼고, 따로 지울 수 있다. agent가 바꾼 .git이나 submodule의 설정은 쓰지 않는다")
    fun findsChangedFiles() {
        listOf("old name.txt", "gone/a.txt").forEach {
            Files.createDirectories(origin.resolve(it).parent)
            origin.resolve(it).writeText(it)
        }
        origin.resolve(".gitignore").writeText("build/\n")
        // 이미 commit된 저장소를 submodule로 넣는다.
        val module: Path = Files.createDirectories(origin.resolve("module"))
        git.run(module, "init", "--quiet")
        module.resolve("m.txt").writeText("m")
        git.run(module, "add", "-A")
        git.run(module, "-c", "user.name=test", "-c", "user.email=test@example.com", "commit", "--quiet", "-m", "m")
        commit("submodule을 넣는다")
        val task: Task = task("tsk_1")
        val directory: Path = manager.prepare(task).directory
        assertEquals(emptyList<String>(), manager.changedFiles(task))

        directory.resolve("file.txt").writeText("고친 내용")
        Files.move(directory.resolve("old name.txt"), directory.resolve("new name.txt"))
        FileSystemUtils.deleteRecursively(directory.resolve("gone"))
        listOf("build/out.txt", "auth/src/new.txt").forEach {
            Files.createDirectories(directory.resolve(it).parent)
            directory.resolve(it).writeText("new")
        }
        // git이 submodule 안에서 실행되면 이 명령이 돈다.
        val marker: Path = temp.resolve("ran")
        git.run(directory.resolve("module"), "init", "--quiet")
        git.run(directory.resolve("module"), "config", "core.fsmonitor", "touch $marker; false")
        directory.resolve(".git").writeText("gitdir: /nowhere")

        assertEquals(
            setOf("file.txt", "old name.txt", "new name.txt", "gone/a.txt", "auth/src/new.txt"),
            manager.changedFiles(task).toSet(),
        )
        manager.removeIgnoredFiles(task)
        assertFalse(directory.resolve("build").exists())
        assertTrue(directory.resolve("auth/src/new.txt").exists())
        assertFalse(marker.exists())
    }

    @Test
    @DisplayName("바뀐 파일을 commit 하나로 만들어 작업의 branch에 push한다. 이 컴퓨터의 hook과 사용자 정보는 쓰지 않는다")
    fun pushesChanges() {
        val task: Task = task("tsk_1")
        val directory: Path = manager.prepare(task).directory
        assertNull(manager.push(task, "바꾼 것이 없다"))
        assertEquals("", git.run(origin, "branch", "--list", task.branchName))

        val marker: Path = temp.resolve("ran")
        listOf("pre-commit", "post-commit", "pre-push").forEach {
            val hook: Path = clone.resolve(".git/hooks/$it").createParentDirectories()
            hook.writeText("#!/bin/sh\ntouch $marker\n")
            hook.toFile().setExecutable(true)
        }
        Files.delete(directory.resolve("file.txt"))
        Files.createDirectories(directory.resolve("src"))
        directory.resolve("src/new file.txt").writeText("새 파일")
        // 특별한 뜻이 있는 이름도 그대로 넣는다.
        directory.resolve(":(top)*").writeText("a")
        directory.resolve(".git").writeText("gitdir: /nowhere")
        // 이 컴퓨터의 설정이 작업 공간 안의 hook을 가리키고, 주소를 다른 곳으로 바꾼다.
        val agentHook: Path = Files.createDirectories(directory.resolve(".githooks")).resolve("post-index-change")
        agentHook.writeText("#!/bin/sh\ntouch $marker\n")
        agentHook.toFile().setExecutable(true)
        git.run(clone, "config", "core.hooksPath", ".githooks")
        git.run(clone, "config", "url.file:///nowhere/.insteadOf", temp.resolve("remote").toUri().toString())

        assertNotNull(manager.push(task, "이슈 #1 작업"))

        assertEquals("이슈 #1 작업|${BOT.name}|${BOT.name}", git.run(origin, "log", "-1", "--format=%s|%an|%cn", task.branchName).trim())
        assertEquals(git.run(origin, "rev-parse", "develop"), git.run(origin, "rev-parse", "${task.branchName}^"))
        assertEquals(
            setOf(".githooks/post-index-change", ":(top)*", "src/new file.txt"),
            git.run(origin, "ls-tree", "-r", "-z", "--name-only", task.branchName).split('\u0000').filter { it.isNotEmpty() }.toSet(),
        )
        assertFalse(marker.exists())
    }

    @Test
    @DisplayName("이미 push한 작업을 다시 push하면 앞의 commit을 대신한다. 서버가 push한 뒤 저장하기 전에 멈췄을 때다")
    fun pushesAgain() {
        val task: Task = task("tsk_1")
        val directory: Path = manager.prepare(task).directory
        directory.resolve("file.txt").writeText("고친 내용")
        directory.resolve("new.txt").writeText("새 파일")
        manager.push(task, "처음")
        assertTrue(manager.exists(task))

        Files.delete(directory.resolve("new.txt"))
        assertNotNull(manager.push(task, "다시"))

        assertEquals("다시", git.run(origin, "log", "-1", "--format=%s", task.branchName).trim())
        assertEquals(git.run(origin, "rev-parse", "develop"), git.run(origin, "rev-parse", "${task.branchName}^"))
        assertEquals("고친 내용", git.run(origin, "show", "${task.branchName}:file.txt"))
        assertEquals("file.txt", git.run(origin, "ls-tree", "-r", "--name-only", task.branchName).trim())
    }

    @Test
    @DisplayName("CI 실패를 고칠 때는 PR의 마지막 commit에서 시작해 그 뒤에 commit을 더한다. agent는 PR이 바꾼 것을 볼 수 있다")
    fun addsCommitToPullRequest() {
        val task: Task = openPullRequest()
        // 사람이 PR에 commit을 더했고, 기준 branch도 앞서갔다.
        commitTo(task.branchName, "person.txt", "사람의 commit")
        commit("develop이 앞서갔다")
        val fix: TaskFix = fixOf(task)

        val workspace: Workspace = manager.prepare(task, fix)

        assertEquals("PR", workspace.directory.resolve("file.txt").readText())
        assertEquals("사람의 commit", workspace.directory.resolve("person.txt").readText())
        fun agentGit(vararg arguments: String): String = git.run(workspace.directory, "--git-dir=${workspace.gitDirectory}", "--work-tree=${workspace.directory}", *arguments).trim()
        assertEquals("file.txt\nperson.txt", agentGit("diff", "--name-only", "pr-base", "HEAD"))
        assertEquals("", agentGit("status", "--porcelain"))

        workspace.directory.resolve("file.txt").writeText("고쳤다")
        assertNotNull(manager.push(task, "CI를 고친다", fix))

        assertEquals(fix.headCommit, git.run(origin, "rev-parse", "${task.branchName}^").trim())
        assertEquals("CI를 고친다", git.run(origin, "log", "-1", "--format=%s", task.branchName).trim())
        assertEquals("file.txt", git.run(origin, "diff", "--name-only", fix.headCommit, task.branchName).trim())
        assertEquals("", git.run(clone, "for-each-ref", "refs/ade").trim())
    }

    @Test
    @DisplayName("고친 commit을 push한 뒤 저장하기 전에 서버가 멈췄으면, 다시 push해도 commit이 늘지 않는다")
    fun pushesFixOnce() {
        val task: Task = openPullRequest()
        val fix: TaskFix = fixOf(task)
        manager.prepare(task, fix).directory.resolve("file.txt").writeText("고쳤다")
        assertNull(manager.findPushed(task, fix))
        manager.push(task, "처음", fix)
        val pushed: String = git.run(origin, "rev-parse", task.branchName)

        assertNotNull(manager.push(task, "다시", fix))
        assertEquals(pushed, git.run(origin, "rev-parse", task.branchName))

        // 그 뒤에 사람이 commit을 더했어도 이미 push한 것을 안다.
        commitTo(task.branchName, "person.txt", "사람")
        assertEquals(pushed.trim(), manager.findPushed(task, fix))
        // 그래서 다음 시도는 시작하지 못한다(AttemptRunner).
        assertThrows(FixDroppedException::class.java) { manager.prepare(task, fix, keepChanges = true) }
        assertNotNull(manager.push(task, "다시", fix))
        assertEquals(pushed, git.run(origin, "rev-parse", "${task.branchName}~1"))

        // branch를 지웠으면 모른다. 저장소를 받지 못한 것은 모르는 것과 다르다.
        git.run(origin, "branch", "-D", task.branchName)
        assertNull(manager.findPushed(task, fix))
        Files.move(origin, origin.resolveSibling("moved.git"))
        assertThrows(TaskPreparationException::class.java) { manager.findPushed(task, fix) }
        Files.move(origin.resolveSibling("moved.git"), origin)
        git.run(origin, "branch", task.branchName, pushed.trim())

        // 작업 공간까지 없어졌으면 처음부터 하지 않고 그만둔다.
        assertThrows(FixDroppedException::class.java) { manager.prepare(task, fix) }
    }

    @Test
    @DisplayName("고치는 사이에 사람이 commit을 더했으면 push하지 않는다. 사람의 commit이 남는다")
    fun keepsCommitOfPerson() {
        val task: Task = openPullRequest()
        val fix: TaskFix = fixOf(task)
        manager.prepare(task, fix).directory.resolve("file.txt").writeText("고쳤다")
        commitTo(task.branchName, "person.txt", "사람의 commit")
        val before: String = git.run(origin, "rev-parse", task.branchName)

        assertThrows(FixDroppedException::class.java) { manager.push(task, "CI를 고친다", fix) }

        assertEquals(before, git.run(origin, "rev-parse", task.branchName))
        assertThrows(FixDroppedException::class.java) { manager.prepare(task, fix) }
    }

    @Test
    @DisplayName("push를 받는 바로 그 사이에 사람이 commit을 더해도 그만둔다. branch가 그대로인데 원격 저장소가 바꾸지 못했으면 실패다")
    fun keepsCommitOfPersonDuringPush() {
        val task: Task = openPullRequest()
        val fix: TaskFix = fixOf(task)
        manager.prepare(task, fix).directory.resolve("file.txt").writeText("고쳤다")
        commitTo(task.branchName, "person.txt", "사람의 commit")
        val person: String = git.run(origin, "rev-parse", task.branchName).trim()
        git.run(origin, "update-ref", "refs/heads/${task.branchName}", fix.headCommit)

        val lock: Path = origin.resolve(".git/refs/heads/${task.branchName}.lock")
        lock.writeText("")
        assertThrows(GitHubUnavailableException::class.java) { manager.push(task, "CI를 고친다", fix) }
        Files.delete(lock)

        // 원격 저장소가 앞의 commit을 확인한 뒤, 바꾸기 전에 사람의 commit이 들어간다.
        val hook: Path = Files.createDirectories(origin.resolve(".git/hooks")).resolve("update")
        hook.writeText("#!/bin/sh\ngit update-ref \"$1\" $person\n")
        hook.toFile().setExecutable(true)
        assertThrows(FixDroppedException::class.java) { manager.push(task, "CI를 고친다", fix) }
        assertEquals(person, git.run(origin, "rev-parse", task.branchName).trim())
    }

    @Test
    @DisplayName("사람이 시킨 PR이 기준 branch와 충돌하면 충돌한 곳을 표시한 채로 시작하고, 푼 것을 둘을 합친 commit 하나로 더한다")
    fun mergesConflictingBase() {
        val task: Task = openPullRequest()
        commitTo(task.branchName, "person.txt", "사람의 commit")
        commit("develop이 앞서갔다")
        commitTo("develop", "other.txt", "상관없는 파일")
        val fix: TaskFix = reviewOf(task)

        val workspace: Workspace = manager.prepare(task, fix)

        val marked = "<<<<<<< HEAD\ndevelop이 앞서갔다\n=======\nPR\n>>>>>>> ${fix.headCommit}\n"
        assertEquals(marked, workspace.directory.resolve("file.txt").readText())
        assertEquals("상관없는 파일", workspace.directory.resolve("other.txt").readText())
        val conflict: MergeConflict = checkNotNull(manager.findConflict(task))
        assertEquals("CONFLICT (content): Merge conflict in file.txt", conflict.description)
        assertEquals(listOf("file.txt"), conflict.unresolvedFiles)
        // agent는 PR이 바꾼 것과 PR의 원래 내용을 볼 수 있다.
        fun agentGit(vararg arguments: String): String = git.run(workspace.directory, "--git-dir=${workspace.gitDirectory}", "--work-tree=${workspace.directory}", *arguments).trim()
        assertEquals("file.txt\nperson.txt", agentGit("diff", "--name-only", "pr-base", "HEAD"))
        assertEquals("PR", agentGit("show", "pr-head:file.txt"))
        assertEquals("", agentGit("status", "--porcelain"))

        workspace.directory.resolve("file.txt").writeText("둘 다")
        assertEquals(emptyList<String>(), manager.findConflict(task)?.unresolvedFiles)
        assertEquals("M file.txt", agentGit("status", "--porcelain"))
        // 기준 branch만 바꾼 파일은 이 PR의 변경이 아니다.
        assertEquals(listOf("file.txt", "person.txt"), manager.changedFiles(task))
        assertNotNull(manager.push(task, "충돌을 푼다", fix))

        assertEquals("${fix.headCommit} ${git.run(origin, "rev-parse", "develop").trim()}", git.run(origin, "log", "-1", "--format=%P", task.branchName).trim())
        assertEquals("file.txt\nperson.txt", git.run(origin, "diff", "--name-only", "develop", task.branchName).trim())
        assertEquals("둘 다", git.run(origin, "show", "${task.branchName}:file.txt"))
        // 이제 충돌하지 않는다.
        git.run(origin, "merge-tree", "--write-tree", "develop", task.branchName)

        // push한 뒤 저장하기 전에 서버가 멈췄어도 commit이 늘지 않는다.
        val pushed: String = git.run(origin, "rev-parse", task.branchName)
        assertNotNull(manager.findPushed(task, fix))
        assertNotNull(manager.push(task, "다시", fix))
        assertEquals(pushed, git.run(origin, "rev-parse", task.branchName))

        manager.remove(task)
        assertEquals("", git.run(clone, "for-each-ref", "refs/ade").trim())
    }

    @Test
    @DisplayName("충돌한 채로 시작했는데 agent가 아무것도 고치지 않았으면 push하지 않는다. push하다 실패했으면 고친 것을 잃지 않는다")
    fun leavesConflictWhenAgentOnlyAnswers() {
        val task: Task = openPullRequest()
        commit("develop이 앞서갔다")
        val fix: TaskFix = reviewOf(task)
        val workspace: Workspace = manager.prepare(task, fix)

        assertEquals(emptyList<String>(), manager.changedFiles(task))
        assertNull(manager.push(task, "답만 했다", fix))
        assertEquals(fix.headCommit, git.run(origin, "rev-parse", task.branchName).trim())

        workspace.directory.resolve("file.txt").writeText("둘 다")
        val lock: Path = origin.resolve(".git/refs/heads/${task.branchName}.lock")
        lock.writeText("")
        assertThrows(GitHubUnavailableException::class.java) { manager.push(task, "충돌을 푼다", fix) }
        Files.delete(lock)
        assertEquals(listOf("file.txt"), manager.changedFiles(task))
        assertNotNull(manager.push(task, "충돌을 푼다", fix))
    }

    @Test
    @DisplayName("충돌을 풀던 것도 이어받는다. 기준 branch가 또 바뀌었으면 처음부터 하고, 검증이 남긴 것만 되돌린다")
    fun keepsResolutionOfConflict() {
        val task: Task = openPullRequest()
        // .gitignore가 빼는 파일도 사람이 PR에 넣었으면 PR의 것이다.
        commitTo(task.branchName, ".gitignore", "*.jar\n")
        git.run(origin, "checkout", "--quiet", task.branchName)
        origin.resolve("kept.jar").writeText("jar")
        git.run(origin, "add", "--force", "kept.jar")
        git.run(origin, "-c", "user.name=test", "-c", "user.email=test@example.com", "commit", "--quiet", "-m", "jar")
        git.run(origin, "checkout", "--quiet", "develop")
        commit("develop이 앞서갔다")
        val fix: TaskFix = reviewOf(task)
        val first: Workspace = manager.prepare(task, fix)
        first.directory.resolve("file.txt").writeText("둘 다")
        val changed: List<String> = manager.changedFiles(task)
        assertEquals(setOf(".gitignore", "file.txt", "kept.jar"), changed.toSet())
        // 검증이 남긴 것.
        first.directory.resolve("dump.txt").writeText("dump")
        first.directory.resolve("build.jar").writeText("build")
        manager.removeIgnoredFiles(task)
        manager.discardChangesExcept(task, changed)
        assertFalse(first.directory.resolve("dump.txt").exists())
        assertFalse(first.directory.resolve("build.jar").exists())

        val kept: Workspace = manager.prepare(task, fix, keepChanges = true)
        assertEquals("둘 다", kept.directory.resolve("file.txt").readText())
        assertEquals("CONFLICT (content): Merge conflict in file.txt", manager.findConflict(task)?.description)
        assertEquals(changed, manager.changedFiles(task))

        commit("develop이 또 앞서갔다")
        val moved: Workspace = manager.prepare(task, fix, keepChanges = true)
        assertTrue("develop이 또 앞서갔다" in moved.directory.resolve("file.txt").readText())
        moved.directory.resolve("file.txt").writeText("셋 다")
        assertNotNull(manager.push(task, "충돌을 푼다", fix))
        assertEquals("jar", git.run(origin, "show", "${task.branchName}:kept.jar"))

        // 그사이 사람이 commit을 더했으면 덮어쓰지 않는다.
        val next: TaskFix = reviewOf(task)
        commit("develop이 다시 앞서갔다")
        manager.prepare(task, next).directory.resolve("file.txt").writeText("넷 다")
        commitTo(task.branchName, "person.txt", "사람의 commit")
        assertThrows(FixDroppedException::class.java) { manager.push(task, "충돌을 푼다", next) }
    }

    @Test
    @DisplayName("한쪽이 지운 파일처럼 표시가 없는 충돌도 무엇이 충돌했는지 알려 준다")
    fun describesConflictWithoutMarkers() {
        val task: Task = openPullRequest()
        git.run(origin, "rm", "--quiet", "file.txt")
        commitTo("develop", "other.txt", "file.txt를 지웠다")

        val fix: TaskFix = reviewOf(task)
        val workspace: Workspace = manager.prepare(task, fix)

        val conflict: MergeConflict = checkNotNull(manager.findConflict(task))
        assertTrue(conflict.description.startsWith("CONFLICT (modify/delete): file.txt deleted in HEAD"), conflict.description)
        assertEquals(emptyList<String>(), conflict.unresolvedFiles)
        assertEquals("PR", workspace.directory.resolve("file.txt").readText())
        workspace.directory.resolve("moved.txt").writeText("PR")
        Files.delete(workspace.directory.resolve("file.txt"))
        assertEquals(setOf("file.txt", "moved.txt"), manager.changedFiles(task).toSet())
        assertNotNull(manager.push(task, "충돌을 푼다", fix))
        assertEquals("moved.txt", git.run(origin, "diff", "--name-only", "develop", task.branchName).trim())
    }

    @Test
    @DisplayName("합칠 수 없는 파일은 어느 쪽의 내용이 남았는지 알려 준다")
    fun describesBinaryConflict() {
        val task: Task = openPullRequest()
        commitTo(task.branchName, "logo.png", "PR\u0000")
        commitTo("develop", "logo.png", "develop\u0000")

        manager.prepare(task, reviewOf(task))

        val lines: List<String> = checkNotNull(manager.findConflict(task)).description.lines()
        assertEquals("표시 없음: logo.png 에는 지금 기준 branch의 내용이 있다", lines.last())
    }

    @Test
    @DisplayName("옮긴 파일이나 가운데 줄에 남은 표시도 찾는다. 문서에 원래 있던 같은 글은 남은 것으로 보지 않는다")
    fun findsLeftMarkers() {
        val task: Task = openPullRequest()
        commitTo(task.branchName, "guide.md", "<<<<<<< HEAD\n=======\nPR\n")
        commit("develop이 앞서갔다")
        commitTo("develop", "guide.md", "<<<<<<< HEAD\n=======\ndevelop\n")
        val directory: Path = manager.prepare(task, reviewOf(task)).directory
        fun unresolved(): Set<String> = checkNotNull(manager.findConflict(task)).unresolvedFiles.toSet()
        assertEquals(setOf("file.txt", "guide.md"), unresolved())

        directory.resolve("guide.md").writeText("<<<<<<< HEAD\n=======\ndevelop\n=======\nPR\n")
        assertEquals(setOf("file.txt", "guide.md"), unresolved())
        directory.resolve("guide.md").writeText("<<<<<<< HEAD\n=======\n둘 다\n")
        assertEquals(setOf("file.txt"), unresolved())
        Files.move(directory.resolve("file.txt"), directory.resolve("moved.txt"))
        assertEquals(setOf("moved.txt"), unresolved())
        Files.delete(directory.resolve("moved.txt"))
        directory.resolve("file.txt").writeText("develop\n=======\nPR\n")
        assertEquals(setOf("file.txt"), unresolved())
        directory.resolve("file.txt").writeText("develop\nPR\n")
        assertEquals(emptySet<String>(), unresolved())
    }

    @Test
    @DisplayName("PR이 이름을 바꾼 파일에서 충돌하면 여는 표시에 경로가 붙는다. 그것도 찾는다")
    fun findsMarkerOfRenamedFile() {
        commitTo("develop", "old.txt", (1..20).joinToString("\n"))
        val task: Task = openPullRequest()
        git.run(origin, "checkout", "--quiet", task.branchName)
        git.run(origin, "mv", "old.txt", "new.txt")
        commitTo(task.branchName, "new.txt", (1..19).joinToString("\n") + "\nPR")
        commitTo("develop", "old.txt", (1..19).joinToString("\n") + "\ndevelop")
        val file: Path = manager.prepare(task, reviewOf(task)).directory.resolve("new.txt")
        assertTrue("<<<<<<< HEAD:old.txt" in file.readText(), file.readText())

        file.writeText("<<<<<<< HEAD:old.txt\ndevelop\nPR\n")

        assertEquals(listOf("new.txt"), manager.findConflict(task)?.unresolvedFiles)
    }

    @Test
    @DisplayName("기준 branch의 것만 남겨 풀어도 합친 commit을 push한다")
    fun pushesResolutionEqualToBase() {
        val task: Task = openPullRequest()
        commit("develop이 앞서갔다")
        val fix: TaskFix = reviewOf(task)
        manager.prepare(task, fix).directory.resolve("file.txt").writeText("develop이 앞서갔다")

        assertNotNull(manager.push(task, "충돌을 푼다", fix))

        assertEquals("", git.run(origin, "diff", "--name-only", "develop", task.branchName))
        assertEquals(fix.headCommit, git.run(origin, "rev-parse", "${task.branchName}^1").trim())
    }

    @Test
    @DisplayName("합쳐 시작했을 때, PR이 전에 바꾼 파일이라도 agent가 고치지 않았으면 실패한 검증이 바꾼 것을 PR의 내용으로 되돌린다")
    fun restoresFilesOfPullRequest() {
        val task: Task = openPullRequest()
        commitTo(task.branchName, "lock.json", "PR의 lock")
        commit("develop이 앞서갔다")
        val directory: Path = manager.prepare(task, reviewOf(task)).directory
        directory.resolve("file.txt").writeText("둘 다")
        val edited: List<String> = manager.editedFiles(task)
        assertEquals(listOf("file.txt"), edited)

        directory.resolve("lock.json").writeText("검증이 바꿨다")
        manager.discardChangesExcept(task, edited)

        assertEquals("PR의 lock둘 다", directory.resolve("lock.json").readText() + directory.resolve("file.txt").readText())
        assertEquals(setOf("file.txt", "lock.json"), manager.changedFiles(task).toSet())
    }

    @Test
    @DisplayName("submodule이 충돌하면 합치지 않고 PR의 마지막 commit에서 시작한다")
    fun leavesSubmoduleConflict() {
        fun link(branch: String, commit: String) {
            git.run(origin, "checkout", "--quiet", branch)
            git.run(origin, "update-index", "--add", "--cacheinfo", "160000,$commit,sub")
            git.run(origin, "-c", "user.name=test", "-c", "user.email=test@example.com", "commit", "--quiet", "-m", "sub")
            git.run(origin, "checkout", "--quiet", "--force", "develop")
        }
        link("develop", "1".repeat(40))
        val task: Task = openPullRequest()
        link(task.branchName, "2".repeat(40))
        link("develop", "3".repeat(40))
        val fix: TaskFix = reviewOf(task)

        val workspace: Workspace = manager.prepare(task, fix)
        val directory: Path = workspace.directory

        assertTrue(workspace.leavesConflict)
        assertEquals(null, manager.findConflict(task))
        directory.resolve("file.txt").writeText("고쳤다")
        assertNotNull(manager.push(task, "고친다", fix))
        assertEquals("file.txt", git.run(origin, "diff", "--name-only", fix.headCommit, task.branchName).trim())
    }

    @Test
    @DisplayName("충돌하지 않거나 CI 실패를 고치는 것이면 기준 branch를 합치지 않고 PR의 마지막 commit에서 시작한다")
    fun startsFromPullRequestWithoutConflict() {
        val task: Task = openPullRequest()
        commitTo("develop", "other.txt", "상관없는 파일")
        val review: Workspace = manager.prepare(task, reviewOf(task))
        assertEquals("PR", review.directory.resolve("file.txt").readText())
        assertFalse(review.directory.resolve("other.txt").exists())
        assertEquals("", git.run(review.directory, "status", "--porcelain"))
        assertFalse(review.leavesConflict)
        assertEquals(null, manager.findConflict(task))

        commit("develop이 앞서갔다")
        assertEquals("PR", manager.prepare(task, fixOf(task)).directory.resolve("file.txt").readText())
        assertEquals(null, manager.findConflict(task))
    }

    @Test
    @DisplayName("PR의 branch가 없어졌으면 그 이유로 실패한다")
    fun rejectsMissingPullRequestBranch() {
        val task: Task = openPullRequest()
        val fix: TaskFix = fixOf(task)
        git.run(origin, "branch", "-D", task.branchName)

        val e: TaskPreparationException = assertThrows(TaskPreparationException::class.java) { manager.prepare(task, fix) }

        assertEquals("저장소에서 PR의 브랜치(${task.branchName})를 받지 못했습니다.", e.reason)
    }

    @Test
    @DisplayName("밖에서 연 PR은 branch의 이름을 몰라도 번호로 받는다. 그사이 commit이 바뀌었으면 그만두고, 치우면 받은 기록도 지운다")
    fun preparesOutsidePullRequest() {
        git.run(origin, "branch", "fix/login", "develop")
        commitTo("fix/login", "file.txt", "밖에서 고쳤다")
        git.run(origin, "update-ref", "refs/pull/12/head", "fix/login")
        git.run(origin, "branch", "-D", "fix/login")
        val head: String = git.run(origin, "rev-parse", "refs/pull/12/head").trim()
        val task: Task = task("tsk_1", issue = 12, kind = TaskKind.REVIEW)
        val fix = TaskFix(task.id, 1, head, FixCause.MergeReview("reviewer"), Instant.EPOCH, result = null, finishedAt = null)

        val workspace: Workspace = manager.prepare(task, fix)

        assertEquals("밖에서 고쳤다", workspace.directory.resolve("file.txt").readText())
        assertEquals(head, manager.startCommit(task))
        manager.remove(task)
        assertEquals("", git.run(clone, "for-each-ref", "refs/ade"))

        git.run(origin, "update-ref", "refs/pull/12/head", "develop")
        assertThrows(FixDroppedException::class.java) { manager.prepare(task, fix) }
        git.run(origin, "update-ref", "-d", "refs/pull/12/head")
        assertEquals("저장소에서 PR #12의 커밋을 받지 못했습니다.", assertThrows(TaskPreparationException::class.java) { manager.prepare(task, fix) }.reason)
    }

    @Test
    @DisplayName("App의 봇 계정으로 커밋한다. 봇 계정이 쓴 GitHub의 병합 커밋은 서버가 푸시한 것으로 보지 않고, 예전 작성자로 푸시한 것은 계속 알아본다")
    fun commitsAsBot() {
        val task: Task = openPullRequest()
        assertEquals("${BOT.name} ${BOT.email} ${BOT.name} ${BOT.email}", git.run(origin, "log", "-1", "--format=%an %ae %cn %ce", task.branchName).trim())
        val fix: TaskFix = fixOf(task)
        fun reset() = git.run(origin, "update-ref", "refs/heads/${task.branchName}", fix.headCommit)
        // 서버를 업데이트하기 전에 푸시했다.
        manager.prepare(task, fix).directory.resolve("file.txt").writeText("고쳤다")
        authors.author = CommitAuthor.UNLINKED
        val old: String = checkNotNull(manager.push(task, "고친다", fix))
        authors.author = BOT
        assertEquals("ade@localhost", git.run(origin, "log", "-1", "--format=%ae", task.branchName).trim())
        assertEquals(old, manager.findPushed(task, fix))

        // GitHub가 PR에 기준 branch를 합쳤다(update-branch). 작성자는 봇이고, 커밋한 쪽은 GitHub다.
        reset()
        commitTo("develop", "base.txt", "앞서갔다")
        git.run(origin, "checkout", "--quiet", task.branchName)
        git.run(origin, "-c", "user.name=GitHub", "-c", "user.email=noreply@github.com", "merge", "--quiet", "--no-ff", "--no-commit", "develop")
        git.run(origin, "-c", "user.name=GitHub", "-c", "user.email=noreply@github.com", "commit", "--quiet", "--author=${BOT.name} <${BOT.email}>", "-m", "Merge branch 'develop'")
        git.run(origin, "checkout", "--quiet", "develop")
        assertNull(manager.findPushed(task, fix))
        assertThrows(FixDroppedException::class.java) { manager.push(task, "고친다", fix) }

        reset()
        val pushed: String = checkNotNull(manager.push(task, "고친다", fix))
        assertEquals(BOT.email, git.run(origin, "log", "-1", "--format=%ae", task.branchName).trim())
        assertEquals(pushed, manager.findPushed(task, fix))
    }

    // PR을 연 작업. file.txt를 고쳤다.
    private fun openPullRequest(): Task {
        val task: Task = task("tsk_1")
        manager.prepare(task).directory.resolve("file.txt").writeText("PR")
        manager.push(task, "이슈를 고친다")
        manager.remove(task)
        return task
    }

    private fun fixOf(task: Task) =
        TaskFix(task.id, 1, git.run(origin, "rev-parse", task.branchName).trim(), FixCause.CiFailure("build", "log"), Instant.EPOCH, result = null, finishedAt = null)

    private fun reviewOf(task: Task) = with(fixOf(task)) {
        TaskFix(taskId, number, headCommit, FixCause.ReviewRequest("https://github.com/octo/sample/pull/1#issuecomment-1", "octo", emptyList(), "/ade"), createdAt, result, finishedAt)
    }

    private fun commitTo(branch: String, file: String, content: String) {
        git.run(origin, "checkout", "--quiet", branch)
        origin.resolve(file).writeText(content)
        git.run(origin, "add", "-A")
        git.run(origin, "-c", "user.name=test", "-c", "user.email=test@example.com", "commit", "--quiet", "-m", content.replace("\u0000", ""))
        git.run(origin, "checkout", "--quiet", "develop")
    }

    @Test
    @DisplayName("UTF-8이 아닌 파일과, 폴더를 바꿔 만든 link도 push한다")
    fun pushesBinaryAndReplacedDirectory() {
        Files.createDirectories(origin.resolve("dir"))
        origin.resolve("dir/x.txt").writeText("x")
        commit("폴더를 넣는다")
        val task: Task = task("tsk_1")
        val directory: Path = manager.prepare(task).directory
        directory.resolve("image.png").writeBytes(NOT_UTF_8)
        FileSystemUtils.deleteRecursively(directory.resolve("dir"))
        // link를 따라가면 지운 파일이 있는 것처럼 보인다.
        Files.createDirectories(directory.resolve("other"))
        directory.resolve("other/x.txt").writeText("other")
        Files.createSymbolicLink(directory.resolve("dir"), Path.of("other"))

        assertNotNull(manager.push(task, "메시지"))

        assertEquals(
            listOf("dir", "file.txt", "image.png", "other/x.txt"),
            git.run(origin, "ls-tree", "-r", "--name-only", task.branchName).trim().lines(),
        )
        assertEquals("${NOT_UTF_8.size}", git.run(origin, "cat-file", "-s", "${task.branchName}:image.png").trim())
    }

    @Test
    @DisplayName("GitHub token으로 로그인하고, 거절당해도 이 컴퓨터에 저장된 다른 로그인을 찾지 않는다")
    fun logsInWithToken() {
        val marker: Path = temp.resolve("asked")
        val logins: MutableList<String?> = CopyOnWriteArrayList()
        val server: HttpServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange ->
            logins += exchange.requestHeaders.getFirst("Authorization")
            exchange.responseHeaders.add("WWW-Authenticate", "Basic realm=\"GitHub\"")
            exchange.sendResponseHeaders(401, -1)
            exchange.close()
        }
        server.start()
        try {
            val gitUrl = "http://127.0.0.1:${server.address.port}"
            val root = WorkspaceRoot(temp.resolve("ade"))
            // 받아 둔 clone에 다른 로그인을 저장하고, 주소만 그 서버로 바꾼다.
            manager.prepare(task("tsk_1"))
            git.run(clone, "config", "remote.origin.url", "$gitUrl/octo/sample.git")
            git.run(clone, "config", "credential.helper", "!touch $marker; echo username=other; echo password=other; :")
            assertThrows(TaskPreparationException::class.java) {
                GitWorkspaceManager(testClones(gitUrl, root, token = "github-token"), ResourceCredentials(mapOf("a" to "other-secret", "b" to "agent-secret")), UNLINKED_AUTHORS, root).prepare(task("tsk_2"))
            }
        } finally {
            server.stop(0)
        }

        val login: String = Base64.getEncoder().encodeToString("x-access-token:github-token".toByteArray())
        assertEquals(setOf<String?>("Basic $login"), logins.toSet())
        assertFalse(marker.exists())
    }

    @Test
    @DisplayName("agent의 token이 들었거나 다른 git 저장소가 들었으면 push하지 않는다")
    fun rejectsUnsafeChanges() {
        val leaked: Task = task("tsk_1")
        manager.prepare(leaked).directory.resolve("config.bin").writeBytes(NOT_UTF_8 + "agent-secret".toByteArray())
        val nested: Task = task("tsk_2")
        val inner: Path = Files.createDirectories(manager.prepare(nested).directory.resolve("inner"))
        git.run(inner, "init", "--quiet")
        inner.resolve("a.txt").writeText("a")

        listOf(leaked, nested).forEach {
            assertThrows(ChangeRejectedException::class.java) { manager.push(it, "메시지") }
            assertEquals("", git.run(origin, "branch", "--list", it.branchName))
        }
    }

    @Test
    @DisplayName("이 컴퓨터의 git이 무시하거나 바꿔 넣게 해 둔 파일도 agent가 만든 그대로 push한다")
    fun ignoresOnlyWhatRepositoryIgnores() {
        val task: Task = task("tsk_1")
        val directory: Path = manager.prepare(task).directory
        // git의 template에서 온 것이 있으면 그것도 따르게 된다.
        assertFalse(clone.resolve(".git/info").exists())
        val ignored: Path = temp.resolve("ignored").apply { writeText("*.local\n") }
        git.run(clone, "config", "core.excludesFile", ignored.toString())
        git.run(clone, "config", "core.attributesFile", temp.resolve("attributes").apply { writeText("*.local text\n") }.toString())
        directory.resolve("settings.local").writeText("새 파일\r\n")

        assertEquals(listOf("settings.local"), manager.changedFiles(task))
        manager.removeIgnoredFiles(task)
        assertNotNull(manager.push(task, "메시지"))
        assertEquals("새 파일\r\n", git.run(origin, "show", "${task.branchName}:settings.local"))
    }

    @Test
    @DisplayName("너무 큰 파일이 들었으면 memory를 다 쓰지 않고, push하지 않는 이유를 알린다")
    fun rejectsHugeChanges() {
        val task: Task = task("tsk_1")
        val directory: Path = manager.prepare(task).directory
        fun write(name: String, megabytes: Long) = RandomAccessFile(directory.resolve(name).toFile(), "rw").use { it.setLength(megabytes * 1024 * 1024) }
        fun assertRejected() {
            val e: ChangeRejectedException = assertThrows(ChangeRejectedException::class.java) { manager.push(task, "메시지") }
            assertTrue(e.reason.contains("너무 큽니다"), e.reason)
            assertEquals("", git.run(origin, "branch", "--list", task.branchName))
        }

        // 하나씩은 GitHub가 받는 크기다.
        write("one.bin", 60)
        write("two.bin", 60)
        assertRejected()
        // 예: 죽은 process가 남긴 heap dump. 이만큼 크면 git이 diff를 만들지 못한다.
        write("java_pid1.hprof", 2048)
        assertRejected()
    }

    @Test
    @DisplayName("큰 파일을 지운 것은 push한다")
    fun pushesHugeDeletion() {
        val names: List<String> = listOf("one.bin", "two.bin")
        names.forEach { name -> RandomAccessFile(origin.resolve(name).toFile(), "rw").use { it.setLength(60L * 1024 * 1024) } }
        commit("큰 파일")
        val task: Task = task("tsk_1")
        val directory: Path = manager.prepare(task).directory
        names.forEach { Files.delete(directory.resolve(it)) }

        assertNotNull(manager.push(task, "메시지"))
        assertFalse(git.run(origin, "ls-tree", "--name-only", task.branchName).contains("one.bin"))
    }

    @Test
    @DisplayName("GitHub가 내용을 보고 거절한 push와 다시 하면 될 수 있는 push를 구분한다")
    fun distinguishesRefusedPush() {
        val task: Task = task("tsk_1")
        manager.prepare(task).directory.resolve("new.txt").writeText("new")
        val hook: Path = origin.resolve(".git/hooks/pre-receive")
        Files.createDirectories(hook.parent)
        hook.writeText("#!/bin/sh\nexit 1\n")
        hook.toFile().setExecutable(true)

        val refused: ChangeRejectedException = assertThrows(ChangeRejectedException::class.java) { manager.push(task, "message") }
        assertEquals("GitHub가 푸시를 거절했습니다(pre-receive hook declined).", refused.reason)

        // 원격 저장소가 잠깐 branch를 바꾸지 못했다.
        Files.delete(hook)
        val lock: Path = origin.resolve(".git/refs/heads/${task.branchName}.lock")
        Files.createDirectories(lock.parent)
        lock.writeText("")
        assertThrows(GitHubUnavailableException::class.java) { manager.push(task, "message") }

        Files.move(origin, origin.resolveSibling("moved.git"))
        assertThrows(IllegalStateException::class.java) { manager.push(task, "message") }
    }

    @Test
    @DisplayName("지우면 폴더와 branch, worktree 기록이 없어진다. link가 가리키는 파일은 지우지 않는다. 두 번 지워도 된다")
    fun removes() {
        val outside: Path = Files.createDirectories(temp.resolve("outside")).resolve("keep.txt").apply { writeText("남을 파일") }
        val workspace: Workspace = manager.prepare(task("tsk_1"))
        Files.createSymbolicLink(workspace.directory.resolve("link"), outside.parent)

        assertEquals(listOf(TaskId("tsk_1")), manager.findAll())

        manager.remove(task("tsk_1"))
        manager.remove(task("tsk_1"))

        assertEquals(emptyList<TaskId>(), manager.findAll())

        assertFalse(workspace.directory.exists())
        assertFalse(workspace.gitDirectory.exists())
        assertTrue(outside.exists())
        assertEquals("", git.run(clone, "branch", "--list", "ade/*"))
        assertEquals(1, git.run(clone, "worktree", "list").trim().lines().size)
    }

    @Test
    @DisplayName("지워진 branch와 이름이 겹치는 기준 branch도 받는다")
    fun fetchesBaseReplacingDeletedBranch() {
        git.run(origin, "branch", "release")
        manager.prepare(task("tsk_1"))
        git.run(origin, "branch", "-D", "release")
        git.run(origin, "branch", "release/1.0")

        assertTrue(manager.prepare(task("tsk_2", base = "release/1.0")).directory.exists())
    }

    @Test
    @DisplayName("서버가 멈출 때 git이 남긴 lock과 받다 만 clone을 치운다. 두면 다음 git이 실패한다")
    fun cleansUpAfterCrash() {
        manager.cleanUp()
        val task: Task = task("tsk_1")
        val workspace: Workspace = manager.prepare(task)
        workspace.directory.resolve("file.txt").writeText("고친 내용")
        val partial: Path = Files.createDirectories(temp.resolve("ade/partial/clone1")).resolve("junk").apply { writeText("junk") }
        val locks: List<Path> = listOf("worktrees/tsk_1/index.lock", "packed-refs.lock", "refs/remotes/origin/develop.lock")
            .map { clone.resolve(".git/$it").apply { writeText("") } }
        assertThrows(IllegalStateException::class.java) { manager.push(task, "메시지") }

        manager.cleanUp()

        assertEquals(emptyList<Path>(), (locks + partial).filter { it.exists() })
        assertNotNull(manager.push(task, "메시지"))
        assertTrue(manager.prepare(task("tsk_2")).directory.exists())
    }

    @Test
    @DisplayName("git이 작업 공간을 만들다 죽었어도 다시 만든다")
    fun preparesAfterKilledWorktreeAdd() {
        val task: Task = task("tsk_1")
        val locked: Path = clone.resolve(".git/worktrees/tsk_1/locked")
        listOf({ manager.cleanUp() }, {}).forEach { restart ->
            manager.prepare(task)
            locked.writeText("initializing")

            restart()

            assertTrue(manager.prepare(task).directory.exists())
            assertFalse(locked.exists())
        }
    }

    @Test
    @DisplayName("GitHub가 잠시 답하지 못한 받기와 push는 기다리면 된다고 알리고, 거절한 것과 구분한다")
    fun distinguishesOutage() {
        var status = 502
        val server: HttpServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange ->
            if (status > 0) exchange.sendResponseHeaders(status, -1)
            exchange.close()
        }
        server.start()
        val task: Task = task("tsk_1")
        manager.prepare(task).directory.resolve("new.txt").writeText("new")
        val root = WorkspaceRoot(temp.resolve("ade"))
        val outside = GitWorkspaceManager(testClones("http://127.0.0.1:${server.address.port}", root), ResourceCredentials(emptyMap()), UNLINKED_AUTHORS, root)

        try {
            // 0은 답하지 않고 끊는다.
            for (outage: Int in listOf(502, 429, 0)) {
                status = outage
                assertThrows(GitHubUnavailableException::class.java, { outside.prepare(task("tsk_2")) }, "$outage")
                assertThrows(GitHubUnavailableException::class.java, { outside.push(task, "message") }, "$outage")
            }
            status = 403
            assertEquals("저장소에서 기준 브랜치(develop)를 받지 못했습니다.", assertThrows(TaskPreparationException::class.java) { outside.prepare(task("tsk_2")) }.reason)
            assertThrows(IllegalStateException::class.java) { outside.push(task, "message") }
        } finally {
            server.stop(0)
        }
        assertThrows(GitHubUnavailableException::class.java) { outside.push(task, "message") }
    }

    @Test
    @DisplayName("git이 적은 오류의 문장으로, 기다리면 되는 실패를 가린다")
    fun readsOutageFromMessage() {
        val clones = testClones(gitUrl = "", WorkspaceRoot(temp.resolve("ade")))
        fun isOutage(message: String): Boolean = clones.isOutage(IllegalStateException("git push: exit 128\n$message"))

        listOf(
            "fatal: unable to access 'https://github.com/o/r.git/': gnutls_handshake() failed: The TLS connection was non-properly terminated.",
            "fatal: unable to access 'https://github.com/o/r.git/': GnuTLS recv error (-110): The TLS connection was non-properly terminated.",
            "fatal: unable to access 'https://github.com/o/r.git/': Could not resolve host: github.com",
            "fatal: unable to access 'https://github.com/o/r.git/': SSL connection timeout",
            "error: RPC failed; curl 56 Recv failure: Connection reset by peer\nfatal: early EOF",
            "error: RPC failed; HTTP 502 curl 22 The requested URL returned error: 502\nfatal: the remote end hung up unexpectedly",
        ).forEach { assertTrue(isOutage(it), it) }
        listOf(
            "fatal: unable to access 'https://github.com/o/r.git/': The requested URL returned error: 403",
            "error: RPC failed; HTTP 413 curl 22 The requested URL returned error: 413\nfatal: the remote end hung up unexpectedly",
            "remote: Repository not found.\nfatal: repository 'https://github.com/o/r.git/' not found",
        ).forEach { assertFalse(isOutage(it), it) }
    }

    @Test
    @DisplayName("기준 branch나 저장소가 없으면 이유를 담아 거절한다. 이유에 경로를 넣지 않는다")
    fun rejectsMissingBase() {
        listOf(task("tsk_1", base = "gone"), task("tsk_2", repo = "octo/gone")).forEach { task ->
            val e: TaskPreparationException = assertThrows(TaskPreparationException::class.java) { manager.prepare(task) }
            assertEquals("저장소에서 기준 브랜치(${task.baseBranch})를 받지 못했습니다.", e.reason)
        }
    }

    private fun commit(content: String) {
        origin.resolve("file.txt").writeText(content)
        git.run(origin, "add", "-A")
        git.run(origin, "-c", "user.name=test", "-c", "user.email=test@example.com", "commit", "-m", content)
    }

    @Test
    @DisplayName("미완성 변경분은 시작한 커밋에 적용할 수 있는 patch로 모으고, .gitignore가 빼는 파일은 담지 않는다")
    fun collectsUnfinishedChanges() {
        val workspace: Workspace = manager.prepare(task("tsk_1"))
        workspace.directory.resolve("file.txt").writeText("하다 만 내용\n")
        workspace.directory.resolve("NewTest.kt").writeText("class NewTest\n")
        workspace.directory.resolve(".gitignore").writeText("build.log\n")
        workspace.directory.resolve("build.log").writeText("결과\n")

        val collected = manager.collectUnfinished(task("tsk_1"), 1024 * 1024) as CollectedChanges.Patch

        assertFalse("build.log\n+++" in collected.patch || "b/build.log" in collected.patch, collected.patch)
        val restored: Workspace = manager.prepare(task("tsk_2"))
        assertEquals(manager.startCommit(task("tsk_2")), collected.baseCommit)
        val patch: Path = temp.resolve("unfinished.patch").also { it.writeText(collected.patch) }
        git.run(restored.directory, "--git-dir=${restored.gitDirectory}", "--work-tree=${restored.directory}", "apply", patch.toString())
        assertEquals("하다 만 내용\n", restored.directory.resolve("file.txt").readText())
        assertEquals("class NewTest\n", restored.directory.resolve("NewTest.kt").readText())
    }

    @Test
    @DisplayName("링크, 바이너리, 인증 정보, 용량 초과가 하나라도 섞이면 전부 보관하지 않는다")
    fun rejectsUnsafeUnfinishedChanges() {
        val outside: Path = temp.resolve("outside.txt").also { it.writeText("밖의 내용") }
        val cases: List<(Path) -> Unit> = listOf(
            { Files.createSymbolicLink(it.resolve("link.txt"), outside) },
            { Files.write(it.resolve("image.bin"), byteArrayOf(1, 0, 2)) },
            { it.resolve(".env").writeText("A=1\n") },
            { it.resolve("config.txt").writeText("agent-secret\n") },
            { it.resolve("big.txt").writeText("a\n".repeat(1000)) },
        )

        cases.forEachIndexed { index, change ->
            val task: Task = task("tsk_$index", issue = index + 1)
            val workspace: Workspace = manager.prepare(task)
            workspace.directory.resolve("file.txt").writeText("함께 바꾼 내용\n")
            change(workspace.directory)

            val collected: CollectedChanges = manager.collectUnfinished(task, 1000)

            assertTrue(collected is CollectedChanges.Rejected, "$index")
        }
        assertEquals(CollectedChanges.None, manager.prepare(task("tsk_none", issue = 9)).let { manager.collectUnfinished(task("tsk_none", issue = 9), 1000) })
    }

    private fun task(id: String, repo: String = "octo/sample", base: String = "develop", issue: Int = 1, kind: TaskKind = TaskKind.CHANGE): Task = Task(
        TaskId(id), repo, issue, null, null, "agent", base, TaskStatus.RUNNING, false, null, null, Instant.EPOCH, Instant.EPOCH, kind = kind,
    )

    companion object {
        // PNG의 앞부분과 EUC-KR의 "가".
        private val NOT_UTF_8: ByteArray = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0, 0xFF.toByte(), 0xB0.toByte(), 0xA1.toByte(), 0xE0.toByte())
    }
}
