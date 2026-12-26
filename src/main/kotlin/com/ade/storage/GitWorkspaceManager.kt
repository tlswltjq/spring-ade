package com.ade.storage

import com.ade.ConditionalOnWorker
import com.ade.domain.ChangeRejectedException
import com.ade.domain.FixDroppedException
import com.ade.domain.GitHubUnavailableException
import com.ade.domain.ResourceCredentials
import com.ade.domain.Task
import com.ade.domain.TaskFix
import com.ade.domain.TaskId
import com.ade.domain.TaskPreparationException
import com.ade.domain.Workspace
import com.ade.domain.WorkspaceManager
import com.ade.domain.WorkspaceManager.Companion.PULL_REQUEST_BASE
import com.ade.domain.WorkspaceRoot
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.name
import org.springframework.stereotype.Component
import org.springframework.util.FileSystemUtils
import org.springframework.util.unit.DataSize

// 서버가 만든 commit의 글쓴이. PR에서 사람이 더한 commit과 구분하는 데도 쓴다(HttpPullRequests).
const val SERVER_EMAIL = "ade@localhost"

// 저장소의 clone(GitClones)에서 작업마다 worktree를 만든다.
//   <root>/tasks/<작업 id>        작업의 worktree
//   <root>/git/<작업 id>          agent에게 보여 줄 git 저장소
@Component
@ConditionalOnWorker
class GitWorkspaceManager(
    private val clones: GitClones,
    private val credentials: ResourceCredentials,
    workspaceRoot: WorkspaceRoot,
) : WorkspaceManager {
    private val git: CommandLine = clones.git
    private val root: Path = workspaceRoot.path.toAbsolutePath().normalize()

    override fun prepare(task: Task, fix: TaskFix?, keepChanges: Boolean): Workspace = clones.locking(task.repo) {
        val base: String = clones.fetch(task.repo, task.baseBranch)
        val clone: Path = clones.path(task.repo)
        val start: String = if (fix == null) base else fetchPullRequest(task, fix)
        val directory: Path = worktreePath(task)
        if (keepChanges && exists(task) && gitInWorktree(task, "rev-parse", "HEAD") == git.run(clone, "rev-parse", "$start^{commit}")) {
            // agent가 바꿨을 수 있어 새로 만든다.
            FileSystemUtils.deleteRecursively(agentGitPath(task))
        } else {
            remove(task)
            Files.createDirectories(directory.parent)
            git.run(clone, "worktree", "add", "--no-track", "-b", task.branchName, directory.toString(), start)
        }
        createAgentGit(task, clone, directory, pullRequestBase = fix?.let { git.run(clone, "merge-base", base, start).trim() })
        get(task)
    }

    // PR의 branch를 받고 마지막 commit을 돌려준다.
    private fun fetchPullRequest(task: Task, fix: TaskFix): String {
        if (readHead(task) != fix.headCommit) throw FixDroppedException(MOVED)
        return fix.headCommit
    }

    private fun readHead(task: Task): String =
        git.run(clones.path(task.repo), "rev-parse", clones.fetch(task.repo, task.branchName, label = "PR의 branch")).trim()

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

    override fun discardChangesExcept(task: Task, files: List<String>) {
        val kept: Set<String> = files.toSet()
        // 치우면 가려져 있던 것이 새로 나올 수 있다(.gitignore가 빼던 파일, .git을 지운 폴더의 안). 더 나오지 않을 때까지 한다.
        repeat(MAX_DISCARDS) {
            val discarded: List<String> = changedFiles(task).filter { it !in kept }
            if (discarded.isEmpty()) return
            discard(task, discarded, kept)
        }
        error("검증이 남긴 파일을 ${MAX_DISCARDS}번 치워도 새로 나온다")
    }

    private fun discard(task: Task, files: List<String>, kept: Set<String>) {
        val tracked: Set<String> = gitInWorktree(task, "ls-tree", "-r", "-z", "--name-only", "--full-tree", "HEAD").split('\u0000').toSet()
        val (changed: List<String>, added: List<String>) = files.partition { it in tracked }
        try {
            // 되돌리기 전에 지운다. 폴더로 바뀐 symbolic link를 먼저 되돌리면 그 link를 따라가 다른 파일을 지운다.
            added.forEach { path ->
                val file: Path = worktreePath(task).resolve(path)
                // 폴더는 그 안에 .git이 있는 것이다. 남겨 둘 파일도 있으면 .git만 지운다.
                delete(if (path.endsWith("/") && kept.any { it.startsWith(path) }) file.resolve(".git") else file)
            }
        } finally {
            // 지울 수 없는 파일이 있어도 원래 있던 파일은 되돌린다.
            if (changed.isNotEmpty()) {
                gitInWorktree(
                    task, "--literal-pathspecs", "restore", "--source=HEAD", "--staged", "--worktree", "--no-recurse-submodules",
                    "--pathspec-from-file=-", "--pathspec-file-nul", input = changed.joinToString("") { "$it\u0000" },
                )
            }
        }
    }

    // symbolic link는 따라가지 않고 link만 지운다. container 안의 경로를 가리켜 여기에는 가리키는 것이 없는 link도 있다.
    private fun delete(path: Path) {
        if (Files.isSymbolicLink(path)) Files.delete(path) else FileSystemUtils.deleteRecursively(path)
    }

    override fun removeIgnoredFiles(task: Task) {
        // -ff는 그 안에 다른 git 저장소가 있어도 지운다.
        gitInWorktree(task, "clean", "--quiet", "-ff", "-d", "-X")
    }

    override fun push(task: Task, message: String, fix: TaskFix?): Boolean {
        // 검증 명령이 바꾼 파일도 들어가게 다시 찾는다.
        val changes: List<Change> = changes(task)
        if (changes.isEmpty()) return false
        // 폴더가 나오는 것은 그 안에 .git이 있을 때뿐이다. 그대로 넣으면 파일은 빠지고 빈 submodule이 된다.
        if (changes.any { it.path.endsWith("/") }) {
            throw ChangeRejectedException("agent가 작업 공간 안에 다른 git 저장소를 만들었습니다.")
        }
        val (deleted: List<Change>, written: List<Change>) = changes.partition { it.deleted }
        // git은 1GB쯤부터 diff를 만들지 못하고 실패하며, 그 전에도 memory를 크게 쓴다. 넣기 전에 본다.
        if (written.any { fileSize(task, it) > MAX_CHANGE_BYTES }) throw ChangeRejectedException(TOO_BIG)
        // git add와 git commit은 쓰지 않는다. submodule 안을 보러 들어가거나, 이 컴퓨터의 서명 설정을 따른다.
        // 지운 것을 먼저 뺀다. 폴더를 지우고 같은 이름의 link를 만들었으면 그 아래의 파일이 없어야 link를 넣을 수 있다.
        gitInWorktree(task, "update-index", "-z", "--force-remove", "--stdin", input = deleted.joinToString("") { "${it.path}\u0000" })
        gitInWorktree(task, "update-index", "-z", "--add", "--stdin", input = written.joinToString("") { "${it.path}\u0000" })
        // 지운 파일의 내용은 push하지 않으므로 읽지 않는다.
        val diff: CommandOutput = git.runBounded(
            worktreePath(task), *inWorktree(task), "diff-index", "--cached", "--patch", "--irreversible-delete", "--text", "--no-ext-diff", "--no-textconv", "HEAD", maxBytes = MAX_CHANGE_BYTES,
        )
        // 다 읽지 않으면 token이 들었는지 알 수 없다.
        if (diff.cut) throw ChangeRejectedException(TOO_BIG)
        if (diff.text.isEmpty()) return false
        // agent는 자기가 쓰는 token을 읽을 수 있다. 저장소에 올라가지 않게 막는다. 숨기려고 바꿔 적은 것까지 찾지는 못한다(ResourceCredentials).
        if (credentials.isIn(diff.text)) {
            throw ChangeRejectedException("바뀐 파일에 agent의 token이 들어 있어 push하지 않았습니다. token을 새로 만들어 주세요.")
        }
        val tree: String = gitInWorktree(task, "write-tree").trim()
        val commit: String = gitInWorktree(task, *AUTHOR, "commit-tree", tree, "-p", "HEAD", input = message).trim()
        val branch = "refs/heads/${task.branchName}"
        // PR을 열기 전에는 이 branch를 서버만 쓴다. push한 뒤 저장하기 전에 서버가 멈췄으면 앞의 commit이 있으므로 덮어쓴다("+").
        // PR을 연 뒤에는 사람도 commit을 더한다. 원격의 branch가 고치려던 commit 그대로일 때만 바꾼다.
        val target: Array<String> = if (fix == null) arrayOf("origin", "+$commit:$branch") else arrayOf("--force-with-lease=$branch:${fix.headCommit}", "origin", "$commit:$branch")
        try {
            clones.locking(task.repo) { clones.runRemote(task.repo, "push", "--quiet", "--no-verify", "--recurse-submodules=no", *target) }
        } catch (e: IllegalStateException) {
            val stale: Boolean = STALE.containsMatchIn(e.message.orEmpty())
            // push를 받는 바로 그 사이에 사람이 commit을 더했으면 원격 저장소가 branch를 바꾸지 못했다고만 한다. 지금의 branch를 다시 본다.
            if (fix != null && (stale || REMOTE_FAILURE.containsMatchIn(e.message.orEmpty()))) {
                if (isPushed(task, fix)) return true
                if (stale || clones.locking(task.repo) { readHead(task) } != fix.headCommit) throw FixDroppedException(MOVED)
            }
            val refused: String? = REMOTE_REJECTED.find(e.message.orEmpty())?.groupValues?.get(1)
            val isOutage: Boolean = if (refused == null) clones.isOutage(e) else REMOTE_FAILURE.containsMatchIn(refused)
            if (isOutage) throw GitHubUnavailableException(e.message.orEmpty(), cause = e)
            if (refused == null) throw e
            // GitHub가 내용을 보고 거절했다. 예: 권한 없이 .github/workflows를 고쳤다. 같은 것을 다시 push해도 같다.
            throw ChangeRejectedException("GitHub가 push를 거절했습니다(${refused.take(300)}).")
        }
        return true
    }

    // 고치기는 commit마다 한 번이라, 그 commit 바로 뒤에 서버가 만든 것은 이 고치기의 것뿐이다.
    override fun isPushed(task: Task, fix: TaskFix): Boolean = clones.locking(task.repo) {
        val head: String = try {
            readHead(task)
        } catch (e: TaskPreparationException) {
            // PR을 병합하고 branch를 지웠으면 이제 알 수 없다. 다른 까닭으로 받지 못했으면 push하지 않은 것으로 보지 않는다.
            if (NO_BRANCH !in e.cause?.message.orEmpty()) throw e
            return@locking false
        }
        git.run(clones.path(task.repo), "log", "--format=%P %ae", "${fix.headCommit}..$head").lines().any { it == "${fix.headCommit} $SERVER_EMAIL" }
    }

    // link면 가리키는 파일이 아니라 link의 크기다.
    private fun fileSize(task: Task, change: Change): Long =
        Files.readAttributes(worktreePath(task).resolve(change.path), BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS).size()

    private fun gitInWorktree(task: Task, vararg arguments: String, input: String = ""): String =
        git.run(worktreePath(task), *inWorktree(task), *arguments, input = input)

    // 작업 공간의 .git을 읽지 않고 서버가 아는 위치를 넘긴다. agent가 .git을 바꿨어도 상관없다.
    private fun inWorktree(task: Task): Array<String> = arrayOf("--git-dir=${gitDirectory(task)}", "--work-tree=${worktreePath(task)}")

    // agent가 git status와 git diff를 쓸 수 있게 한다. clone을 그대로 보여 주면 다른 작업의 branch까지 보인다.
    // agent가 이미 고친 작업 공간에서도 부른다. submodule 안을 보러 들어가지 않게 한다. 거기의 .git은 agent가 바꿨을 수 있다.
    private fun createAgentGit(task: Task, clone: Path, worktree: Path, pullRequestBase: String?) {
        val directory: Path = Files.createDirectories(agentGitPath(task))
        val branch = "refs/heads/${task.branchName}"
        val inWorktree: Array<String> = arrayOf("--git-dir=$directory", "--work-tree=$worktree")
        git.run(worktree, *inWorktree, "init", "--quiet")
        // init이 적는 이 컴퓨터의 경로는 container 안에 없다. 지우면 .git이 있는 폴더를 작업 공간으로 본다.
        git.run(worktree, *inWorktree, "config", "--unset", "core.worktree")
        git.run(worktree, *inWorktree, "config", "core.autocrlf", "false")
        git.run(worktree, *inWorktree, "fetch", "--quiet", "--no-recurse-submodules", "--depth=1", clone.toUri().toString(), "$branch:$branch")
        // PR이 바꾼 것을 볼 수 있게, 갈라져 나온 commit도 하나 넣는다.
        if (pullRequestBase != null) {
            val shared = "refs/ade/bases/${task.id.value}"
            git.run(clone, "update-ref", shared, pullRequestBase)
            git.run(worktree, *inWorktree, "fetch", "--quiet", "--no-recurse-submodules", "--depth=1", clone.toUri().toString(), "$shared:refs/heads/$PULL_REQUEST_BASE")
            git.run(clone, "update-ref", "-d", shared)
        }
        git.run(worktree, *inWorktree, "symbolic-ref", "HEAD", branch)
        // 파일은 그대로 두고 index만 채운다.
        git.run(worktree, *inWorktree, "reset", "--quiet", "--mixed")
    }

    override fun cleanUp() {
        clones.cleanUp()
    }

    // agent가 worktree의 .git을 바꿨을 수 있어 그 안에서 git을 실행하지 않는다. 폴더를 지우고 clone 쪽의 기록을 정리한다.
    override fun remove(task: Task) {
        // symbolic link는 따라가지 않고 link만 지운다.
        FileSystemUtils.deleteRecursively(worktreePath(task))
        clones.locking(task.repo) { if (Files.exists(clones.path(task.repo))) removeRecord(task) }
        // 마지막에 지운다. 도중에 서버가 멈춰도 덜 지운 것을 알 수 있다(findAll).
        FileSystemUtils.deleteRecursively(agentGitPath(task))
    }

    // clone 쪽의 기록은 같은 작업을 다시 준비할 때 정리한다(prepare).
    override fun removeAll() = listOf("tasks", "git").forEach { FileSystemUtils.deleteRecursively(root.resolve(it)) }

    override fun freeSpace(): DataSize {
        // 첫 작업을 하기 전에는 아직 없다.
        val existing: Path = generateSequence(root.toAbsolutePath()) { it.parent }.first { Files.exists(it) }
        return DataSize.ofBytes(Files.getFileStore(existing).usableSpace)
    }

    private fun removeRecord(task: Task) {
        val clone: Path = clones.path(task.repo)
        // git이 worktree를 만들다 죽었으면 남는다. 두면 prune이 이 기록을 건너뛴다.
        Files.deleteIfExists(gitDirectory(task).resolve("locked"))
        git.run(clone, "worktree", "prune")
        if (git.run(clone, "branch", "--list", task.branchName).isNotBlank()) {
            git.run(clone, "branch", "-D", task.branchName)
        }
    }

    private fun gitDirectory(task: Task): Path = clones.path(task.repo).resolve(".git/worktrees").resolve(task.id.value)

    private fun agentGitPath(task: Task): Path = root.resolve("git").resolve(task.id.value)

    private fun worktreePath(task: Task): Path = root.resolve("tasks").resolve(task.id.value)

    companion object {
        // GitHub는 100MB가 넘는 파일을 받지 않는다. diff를 memory에 올려 살피므로 바뀐 내용 전체도 그만큼으로 막는다.
        private const val MAX_CHANGE_BYTES = 100 * 1024 * 1024
        private const val TOO_BIG = "바뀐 내용이 너무 큽니다(${MAX_CHANGE_BYTES shr 20}MB 넘음). 빌드 결과나 dump가 들었는지 확인해 주세요."

        // 실패한 검증이 남긴 것을 치우는 횟수. 보통 한 번이면 된다.
        private const val MAX_DISCARDS = 20

        private const val MOVED = "PR에 다른 commit이 더해져 고치지 않았습니다."

        private const val NO_BRANCH = "couldn't find remote ref"

        // 예: ! [rejected] 1a2b3c -> ade/task-… (stale info)
        private val STALE = Regex("""\[rejected] .* \(stale info\)""")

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
        private val AUTHOR: Array<String> = arrayOf("-c", "user.name=spring-ade", "-c", "user.email=$SERVER_EMAIL")
    }
}
