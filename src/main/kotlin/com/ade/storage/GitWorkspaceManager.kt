package com.ade.storage

import com.ade.ConditionalOnWorker
import com.ade.domain.ChangeRejectedException
import com.ade.domain.GitHubConnection
import com.ade.domain.ResourceCredentials
import com.ade.domain.Task
import com.ade.domain.TaskId
import com.ade.domain.TaskPreparationException
import com.ade.domain.Workspace
import com.ade.domain.WorkspaceManager
import com.ade.domain.WorkspaceRoot
import java.io.IOException
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.BasicFileAttributes
import java.time.Duration
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.locks.ReentrantLock
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.name
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Component
import org.springframework.util.FileSystemUtils

// 저장소마다 clone 하나를 두고, 작업마다 worktree를 만든다.
//   <root>/repos/<owner>/<name>   서버만 쓰는 clone. 처음 쓸 때 받는다.
//   <root>/partial                받는 중인 clone
//   <root>/tasks/<작업 id>        작업의 worktree
//   <root>/git/<작업 id>          agent에게 보여 줄 git 저장소
@Component
@ConditionalOnWorker
class GitWorkspaceManager(
    private val gitHubConnection: GitHubConnection,
    private val credentials: ResourceCredentials,
    workspaceRoot: WorkspaceRoot,
) : WorkspaceManager {
    private val log: Logger = LoggerFactory.getLogger(javaClass)
    private val git = CommandLine("git", Duration.ofMinutes(10), gitEnvironment(gitHubConnection))
    private val root: Path = workspaceRoot.path.toAbsolutePath().normalize()
    private val partialRoot: Path = root.resolve("partial")

    // 저장소마다 하나. 같은 clone의 branch와 worktree를 함께 고치면 git이 서로의 lock에 걸려 실패한다.
    private val cloneLocks = ConcurrentHashMap<String, ReentrantLock>()

    override fun prepare(task: Task): Workspace = lockingClone(task) {
        val clone: Path = clonePath(task)
        val base = "refs/remotes/origin/${task.baseBranch}"
        try {
            if (!Files.exists(clone)) {
                clone(task.repo, clone)
            }
            // 지워진 branch의 기록을 먼저 없앤다. release가 남아 있으면 release/1.0을 받지 못한다.
            gitRemote(task.repo, clone, "remote", "prune", "origin")
            gitRemote(task.repo, clone, "fetch", "--no-tags", "origin", "+refs/heads/${task.baseBranch}:$base")
        } catch (e: IllegalStateException) {
            log.error("저장소를 받지 못했다: task={}", task.id.value, e)
            throw TaskPreparationException("저장소에서 기준 branch(${task.baseBranch})를 받지 못했습니다.")
        }

        remove(task)
        val directory: Path = worktreePath(task)
        Files.createDirectories(directory.parent)
        git.run(clone, "worktree", "add", "--no-track", "-b", task.branchName, directory.toString(), base)
        createAgentGit(task, clone, directory)
        get(task)
    }

    // 서버가 멈추는 중이면 기다리지 않고 InterruptedException을 던진다.
    private fun <T> lockingClone(task: Task, action: () -> T): T {
        val lock: ReentrantLock = cloneLocks.computeIfAbsent(task.repo) { ReentrantLock() }
        lock.lockInterruptibly()
        try {
            return action()
        } finally {
            lock.unlock()
        }
    }

    // 지우다 멈췄으면 agent의 git 저장소만 남아 있을 수 있다(remove).
    override fun findAll(): List<TaskId> = listOf("tasks", "git").map { root.resolve(it) }.filter { Files.isDirectory(it) }
        .flatMap { it.listDirectoryEntries() }.map { TaskId(it.name) }.distinct()

    override fun exists(task: Task): Boolean =
        Files.isDirectory(worktreePath(task)) && Files.isDirectory(gitDirectory(task))

    override fun get(task: Task): Workspace = Workspace(worktreePath(task), task.branchName, agentGitPath(task))

    override fun changedFiles(task: Task): List<String> = changes(task).map { it.path }

    private class Change(val path: String, val deleted: Boolean)

    private fun changes(task: Task): List<Change> =
        // submodule 안은 보지 않는다. 그 안의 .git은 agent가 바꿨을 수 있고, 거기서 git이 실행되면 agent가 적은 명령이 서버에서 돈다.
        gitInWorktree(task, "status", "--porcelain", "-z", "--no-renames", "--untracked-files=all", "--ignore-submodules=all")
            .split('\u0000').filter { it.isNotEmpty() }
            // "XY 경로". XY는 바뀐 종류고 D가 지운 것이다.
            .map { Change(path = it.drop(3), deleted = 'D' in it.take(2)) }

    override fun removeIgnoredFiles(task: Task) {
        // -ff는 그 안에 다른 git 저장소가 있어도 지운다.
        gitInWorktree(task, "clean", "--quiet", "-ff", "-d", "-X")
    }

    override fun push(task: Task, message: String): Boolean {
        // 검증 명령이 바꾼 파일도 들어가게 다시 찾는다.
        val changes: List<Change> = changes(task)
        if (changes.isEmpty()) return false
        // 폴더가 나오는 것은 그 안에 .git이 있을 때뿐이다. 그대로 넣으면 파일은 빠지고 빈 submodule이 된다.
        if (changes.any { it.path.endsWith("/") }) {
            throw ChangeRejectedException("agent가 작업 공간 안에 다른 git 저장소를 만들었습니다.")
        }
        // git add와 git commit은 쓰지 않는다. submodule 안을 보러 들어가거나, 이 컴퓨터의 서명 설정을 따른다.
        // 지운 것을 먼저 뺀다. 폴더를 지우고 같은 이름의 link를 만들었으면 그 아래의 파일이 없어야 link를 넣을 수 있다.
        val (deleted: List<Change>, written: List<Change>) = changes.partition { it.deleted }
        gitInWorktree(task, "update-index", "-z", "--force-remove", "--stdin", input = deleted.joinToString("") { "${it.path}\u0000" })
        gitInWorktree(task, "update-index", "-z", "--add", "--stdin", input = written.joinToString("") { "${it.path}\u0000" })
        val diff: String = gitInWorktree(task, "diff-index", "--cached", "--patch", "--text", "--no-ext-diff", "--no-textconv", "HEAD")
        if (diff.isEmpty()) return false
        // agent는 자기가 쓰는 token을 읽을 수 있다. 저장소에 올라가지 않게 막는다. 다른 모양으로 바꿔 적은 것은 찾지 못한다.
        if (credentials.all.any { diff.contains(it) }) {
            throw ChangeRejectedException("바뀐 파일에 agent의 token이 들어 있어 push하지 않았습니다. token을 새로 만들어 주세요.")
        }
        // 이 branch는 서버만 쓴다. push한 뒤 저장하기 전에 서버가 멈췄으면 앞의 commit이 있으므로 덮어쓴다("+").
        val tree: String = gitInWorktree(task, "write-tree").trim()
        val commit: String = gitInWorktree(task, *AUTHOR, "commit-tree", tree, "-p", "HEAD", input = message).trim()
        try {
            lockingClone(task) {
                gitRemote(task.repo, clonePath(task), "push", "--quiet", "--no-verify", "--recurse-submodules=no", "origin", "+$commit:refs/heads/${task.branchName}")
            }
        } catch (e: IllegalStateException) {
            // GitHub가 내용을 보고 거절했다. 예: 권한 없이 .github/workflows를 고쳤다. 같은 것을 다시 push해도 같다.
            val refused: String = REMOTE_REJECTED.find(e.message.orEmpty())?.groupValues?.get(1) ?: throw e
            if (REMOTE_FAILURE.containsMatchIn(refused)) throw e
            throw ChangeRejectedException("GitHub가 push를 거절했습니다(${refused.take(300)}).")
        }
        return true
    }

    // 작업 공간의 .git을 읽지 않고 서버가 아는 위치를 넘긴다. agent가 .git을 바꿨어도 상관없다.
    private fun gitInWorktree(task: Task, vararg arguments: String, input: String = ""): String {
        return git.run(worktreePath(task), "--git-dir=${gitDirectory(task)}", "--work-tree=${worktreePath(task)}", *arguments, input = input)
    }

    // agent가 git status와 git diff를 쓸 수 있게 한다. clone을 그대로 보여 주면 다른 작업의 branch까지 보인다.
    private fun createAgentGit(task: Task, clone: Path, worktree: Path) {
        val directory: Path = Files.createDirectories(agentGitPath(task))
        val branch = "refs/heads/${task.branchName}"
        val inWorktree: Array<String> = arrayOf("--git-dir=$directory", "--work-tree=$worktree")
        git.run(worktree, *inWorktree, "init", "--quiet")
        // init이 적는 이 컴퓨터의 경로는 container 안에 없다. 지우면 .git이 있는 폴더를 작업 공간으로 본다.
        git.run(worktree, *inWorktree, "config", "--unset", "core.worktree")
        git.run(worktree, *inWorktree, "config", "core.autocrlf", "false")
        git.run(worktree, *inWorktree, "fetch", "--quiet", "--depth=1", clone.toUri().toString(), "$branch:$branch")
        git.run(worktree, *inWorktree, "symbolic-ref", "HEAD", branch)
        // 파일은 그대로 두고 index만 채운다.
        git.run(worktree, *inWorktree, "reset", "--quiet", "--mixed")
    }

    override fun cleanUp() {
        try {
            FileSystemUtils.deleteRecursively(partialRoot)
        } catch (e: IOException) {
            // 지난번 서버의 git이 아직 받는 중이다. 새 clone은 다른 폴더에 받으므로 남아도 된다. 다음에 시작할 때 지운다.
            log.warn("받다 만 clone을 지우지 못했다", e)
        }
        // 서버만 강제로 끝나면 git은 하던 일을 마저 하고 lock을 지운다. 잠시 기다려도 남아 있으면 git도 함께 끝난 것이다.
        var waits = 0
        while (locks().isNotEmpty() && waits++ < LOCK_WAITS) Thread.sleep(LOCK_WAIT_MILLIS)
        locks().forEach {
            log.warn("git이 남긴 lock을 지운다: {}", it)
            Files.deleteIfExists(it)
        }
    }

    // clone에는 .git만 있다(--no-checkout). 작업 공간의 index를 잠그는 lock도 그 안에 있다.
    private fun locks(): List<Path> {
        val locks: MutableList<Path> = mutableListOf()
        val visitor = object : SimpleFileVisitor<Path>() {
            override fun visitFile(file: Path, attributes: BasicFileAttributes): FileVisitResult {
                // locked는 worktree를 만드는 동안 git이 두는 파일이다.
                if (file.fileName.toString().endsWith(".lock") || (file.endsWith("locked") && file.parent.parent.endsWith(".git/worktrees"))) locks.add(file)
                return FileVisitResult.CONTINUE
            }

            // 보는 사이에 git이 지웠다.
            override fun visitFileFailed(file: Path, e: IOException): FileVisitResult = FileVisitResult.CONTINUE

            override fun postVisitDirectory(directory: Path, e: IOException?): FileVisitResult = FileVisitResult.CONTINUE
        }
        Files.walkFileTree(root.resolve("repos"), visitor)
        return locks
    }

    // agent가 worktree의 .git을 바꿨을 수 있어 그 안에서 git을 실행하지 않는다. 폴더를 지우고 clone 쪽의 기록을 정리한다.
    override fun remove(task: Task) {
        // symbolic link는 따라가지 않고 link만 지운다.
        FileSystemUtils.deleteRecursively(worktreePath(task))
        lockingClone(task) { if (Files.exists(clonePath(task))) removeRecord(task) }
        // 마지막에 지운다. 도중에 서버가 멈춰도 덜 지운 것을 알 수 있다(findAll).
        FileSystemUtils.deleteRecursively(agentGitPath(task))
    }

    private fun removeRecord(task: Task) {
        val clone: Path = clonePath(task)
        // git이 worktree를 만들다 죽었으면 남는다. 두면 prune이 이 기록을 건너뛴다.
        Files.deleteIfExists(gitDirectory(task).resolve("locked"))
        git.run(clone, "worktree", "prune")
        if (git.run(clone, "branch", "--list", task.branchName).isNotBlank()) {
            git.run(clone, "branch", "-D", task.branchName)
        }
    }

    // 받다가 서버가 꺼지면 반쯤 받은 폴더가 남는다. 다 받은 뒤에 제자리로 옮겨, 있으면 온전한 clone이게 한다.
    private fun clone(repo: String, target: Path) {
        // 지난번 서버의 git이 아직 받는 중일 수 있어 폴더를 함께 쓰지 않는다.
        val partial: Path = Files.createTempDirectory(Files.createDirectories(partialRoot), "clone")
        Files.createDirectories(target.parent)
        // 줄바꿈을 바꾸지 않는다. Windows의 git은 CRLF로 바꾸기도 하는데, agent는 Linux container에서 실행된다.
        gitRemote(repo, target.parent, "clone", "--no-checkout", "--config", "core.autocrlf=false", url(repo), partial.toString())
        Files.move(partial, target, StandardCopyOption.ATOMIC_MOVE)
    }

    // GitHub에 연결하는 명령. 이 컴퓨터의 설정(url.*.insteadOf)이 주소를 SSH로 바꾸면 GitHub token 대신 SSH key를 쓰게 된다.
    // 가장 길게 맞는 것이 이기므로, 저장소의 주소 전체를 자기 자신으로 바꾸게 해 둔다.
    private fun gitRemote(repo: String, directory: Path, vararg arguments: String): String =
        git.run(directory, "-c", "url.${url(repo)}.insteadOf=${url(repo)}", "-c", "url.${url(repo)}.pushInsteadOf=${url(repo)}", *arguments)

    private fun url(repo: String): String = "${gitHubConnection.gitUrl}/$repo.git"

    private fun clonePath(task: Task): Path = root.resolve("repos").resolve(task.repo)

    private fun gitDirectory(task: Task): Path = clonePath(task).resolve(".git/worktrees").resolve(task.id.value)

    private fun agentGitPath(task: Task): Path = root.resolve("git").resolve(task.id.value)

    private fun worktreePath(task: Task): Path = root.resolve("tasks").resolve(task.id.value)

    companion object {
        private const val LOCK_WAITS = 100
        private const val LOCK_WAIT_MILLIS = 100L

        // 예: ! [remote rejected] 1a2b3c -> ade/task-… (pre-receive hook declined)
        private val REMOTE_REJECTED = Regex("""\[remote rejected] .* \((.+)\)""")

        // 내용과 상관없이 원격 저장소가 branch를 바꾸지 못했다. 나중에 다시 push하면 될 수 있다.
        // 같은 lock도 원격의 git 버전에 따라 다르게 적힌다(2.43은 "failed to update ref", 2.56은 "reference already exists").
        private val REMOTE_FAILURE = Regex(
            "failed to update ref|cannot lock ref|failed to lock|transaction failed to start|reference already exists|" +
                "reference does not exist|incorrect old value provided|internal server error",
            RegexOption.IGNORE_CASE,
        )

        // 이 컴퓨터의 git 설정에 있는 이름과 email을 쓰지 않는다.
        private val AUTHOR: Array<String> = arrayOf("-c", "user.name=spring-ade", "-c", "user.email=ade@localhost")

        // 모든 git에 넣는 설정. 이 컴퓨터의 설정보다 앞선다.
        private fun gitEnvironment(connection: GitHubConnection): Map<String, String> {
            val login: String = Base64.getEncoder().encodeToString("x-access-token:${connection.token}".toByteArray())
            val settings: List<Pair<String, String>> = listOf(
                // GitHub token. 인자나 파일에 적지 않는다.
                "http.${connection.gitUrl}/.extraHeader" to "Authorization: Basic $login",
                // 이 컴퓨터에 저장된 다른 로그인으로 대신하지 않는다.
                "credential.helper" to "",
                // hook을 실행하지 않는다. 경로가 상대 경로면 agent가 만든 파일이 서버에서 실행된다.
                "core.hooksPath" to "/dev/null",
                "core.fsmonitor" to "false",
            )
            return settings.flatMapIndexed { index, (key, value) -> listOf("GIT_CONFIG_KEY_$index" to key, "GIT_CONFIG_VALUE_$index" to value) }
                .toMap() + ("GIT_CONFIG_COUNT" to "${settings.size}")
        }
    }
}
