package com.ade.storage

import com.ade.ConditionalOnWorker
import com.ade.domain.GitHubConnection
import com.ade.domain.Task
import com.ade.domain.TaskPreparationException
import com.ade.domain.Workspace
import com.ade.domain.WorkspaceManager
import com.ade.domain.WorkspaceRoot
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.time.Duration
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Component
import org.springframework.util.FileSystemUtils

// 저장소마다 clone 하나를 두고, 작업마다 worktree를 만든다.
//   <root>/repos/<owner>/<name>   서버만 쓰는 clone. 처음 쓸 때 받는다.
//   <root>/tasks/<작업 id>        작업의 worktree
//   <root>/git/<작업 id>          agent에게 보여 줄 git 저장소
@Component
@ConditionalOnWorker
class GitWorkspaceManager(
    private val gitHubConnection: GitHubConnection,
    workspaceRoot: WorkspaceRoot,
) : WorkspaceManager {
    private val log: Logger = LoggerFactory.getLogger(javaClass)
    private val git = CommandLine("git", Duration.ofMinutes(10))
    private val root: Path = workspaceRoot.path.toAbsolutePath().normalize()

    override fun prepare(task: Task): Workspace {
        val clone: Path = clonePath(task)
        val base = "refs/remotes/origin/${task.baseBranch}"
        try {
            if (!Files.exists(clone)) {
                clone(task.repo, clone)
            }
            // 지워진 branch의 기록을 먼저 없앤다. release가 남아 있으면 release/1.0을 받지 못한다.
            git.run(clone, "remote", "prune", "origin")
            git.run(clone, "fetch", "--no-tags", "origin", "+refs/heads/${task.baseBranch}:$base")
        } catch (e: IllegalStateException) {
            log.error("저장소를 받지 못했다: task={}", task.id.value, e)
            throw TaskPreparationException("저장소에서 기준 branch(${task.baseBranch})를 받지 못했습니다.")
        }

        remove(task)
        val directory: Path = worktreePath(task)
        Files.createDirectories(directory.parent)
        git.run(clone, "worktree", "add", "--no-track", "-b", task.branchName, directory.toString(), base)
        createAgentGit(task, clone, directory)
        return get(task)
    }

    override fun get(task: Task): Workspace = Workspace(worktreePath(task), task.branchName, agentGitPath(task))

    override fun changedFiles(task: Task): List<String> =
        // submodule 안은 보지 않는다. 그 안의 .git은 agent가 바꿨을 수 있고, 거기서 git이 실행되면 agent가 적은 명령이 서버에서 돈다.
        gitInWorktree(task, "status", "--porcelain", "-z", "--no-renames", "--untracked-files=all", "--ignore-submodules=all")
            .split('\u0000').filter { it.isNotEmpty() }
            // "XY 경로". XY는 바뀐 종류다.
            .map { it.drop(3) }

    override fun removeIgnoredFiles(task: Task) {
        // -ff는 그 안에 다른 git 저장소가 있어도 지운다.
        gitInWorktree(task, "clean", "--quiet", "-ff", "-d", "-X")
    }

    // 작업 공간의 .git을 읽지 않고 서버가 아는 위치를 넘긴다. agent가 .git을 바꿨어도 상관없다.
    private fun gitInWorktree(task: Task, vararg arguments: String): String {
        val gitDirectory: Path = clonePath(task).resolve(".git/worktrees").resolve(task.id.value)
        return git.run(worktreePath(task), "--git-dir=$gitDirectory", "--work-tree=${worktreePath(task)}", *arguments)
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

    // agent가 worktree의 .git을 바꿨을 수 있어 그 안에서 git을 실행하지 않는다. 폴더를 지우고 clone 쪽의 기록을 정리한다.
    override fun remove(task: Task) {
        // symbolic link는 따라가지 않고 link만 지운다.
        FileSystemUtils.deleteRecursively(worktreePath(task))
        FileSystemUtils.deleteRecursively(agentGitPath(task))
        val clone: Path = clonePath(task)
        if (!Files.exists(clone)) return
        git.run(clone, "worktree", "prune")
        if (git.run(clone, "branch", "--list", task.branchName).isNotBlank()) {
            git.run(clone, "branch", "-D", task.branchName)
        }
    }

    // 받다가 서버가 꺼지면 반쯤 받은 폴더가 남는다. 다 받은 뒤에 제자리로 옮겨, 있으면 온전한 clone이게 한다.
    private fun clone(repo: String, target: Path) {
        val partial: Path = target.resolveSibling("${target.fileName}.partial")
        FileSystemUtils.deleteRecursively(partial)
        Files.createDirectories(target.parent)
        // 줄바꿈을 바꾸지 않는다. Windows의 git은 CRLF로 바꾸기도 하는데, agent는 Linux container에서 실행된다.
        git.run(
            target.parent, "clone", "--no-checkout", "--config", "core.autocrlf=false",
            "${gitHubConnection.gitUrl}/$repo.git", partial.toString(),
        )
        Files.move(partial, target, StandardCopyOption.ATOMIC_MOVE)
    }

    private fun clonePath(task: Task): Path = root.resolve("repos").resolve(task.repo)

    private fun agentGitPath(task: Task): Path = root.resolve("git").resolve(task.id.value)

    private fun worktreePath(task: Task): Path = root.resolve("tasks").resolve(task.id.value)
}
