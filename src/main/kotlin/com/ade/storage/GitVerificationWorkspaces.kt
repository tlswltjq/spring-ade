package com.ade.storage

import com.ade.ConditionalOnAppMode
import com.ade.ConditionalOnWorker
import com.ade.domain.RepositoryRef
import com.ade.domain.VerificationId
import com.ade.domain.VerificationWorkspace
import com.ade.domain.VerificationWorkspaces
import com.ade.domain.Workspace
import com.ade.domain.WorkspaceRoot
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Component

// 저장소의 clone(GitClones)에서 확인마다 worktree를 만든다. 작업의 branch는 만들지 않는다.
//   <root>/verifications/<확인 id>       확인의 worktree
//   <root>/verifications/<확인 id>.git   container에 보여 줄 git 저장소. 확인하는 commit 하나만 들어 있다.
@Component
@ConditionalOnAppMode
@ConditionalOnWorker
class GitVerificationWorkspaces(
    private val clones: GitClones,
    workspaceRoot: WorkspaceRoot,
) : VerificationWorkspaces {
    private val log: Logger = LoggerFactory.getLogger(javaClass)
    private val git: CommandLine = clones.git
    private val root: Path = workspaceRoot.path.toAbsolutePath().normalize().resolve("verifications")

    override fun prepare(id: VerificationId, repository: RepositoryRef, baseBranch: String): VerificationWorkspace = clones.locking(repository) {
        cleanLeftovers()
        val fetched: String = clones.fetch(repository, baseBranch)
        val clone: Path = clones.path(repository)
        val commit: String = git.run(clone, "rev-parse", "--verify", "$fetched^{commit}").trim()
        Files.createDirectories(root)
        git.run(clone, "worktree", "prune")
        clones.loggedInGit(repository).run(clone, "worktree", "add", "--detach", worktreePath(id).toString(), commit)
        createGit(id, clone, fetched, baseBranch)
        VerificationWorkspace(Workspace(worktreePath(id), baseBranch, gitPath(id)), commit)
    }

    // 작업의 것(GitWorkspaceManager.createAgentGit)과 같은 모양이다. clone을 그대로 보여 주면 작업의 branch까지 보인다.
    private fun createGit(id: VerificationId, clone: Path, fetched: String, baseBranch: String) {
        val worktree: Path = worktreePath(id)
        val directory: Path = Files.createDirectories(gitPath(id))
        val inWorktree: Array<String> = arrayOf("--git-dir=$directory", "--work-tree=$worktree")
        val branch = "refs/heads/$baseBranch"
        git.run(worktree, *inWorktree, "init", "--quiet")
        // init이 적는 이 컴퓨터의 경로는 container 안에 없다.
        git.run(worktree, *inWorktree, "config", "--unset", "core.worktree")
        git.run(worktree, *inWorktree, "config", "core.autocrlf", "false")
        git.run(worktree, *inWorktree, "fetch", "--quiet", "--no-recurse-submodules", "--depth=1", clone.toUri().toString(), "$fetched:$branch")
        git.run(worktree, *inWorktree, "symbolic-ref", "HEAD", branch)
        // 파일은 그대로 두고 index만 채운다.
        git.run(worktree, *inWorktree, "reset", "--quiet", "--mixed")
    }

    // 검증이 worktree의 .git을 바꿨을 수 있어 그 안에서 git을 실행하지 않는다. 폴더를 지우고 clone 쪽의 기록을 정리한다.
    override fun remove(id: VerificationId, repository: RepositoryRef) {
        listOf(worktreePath(id), gitPath(id)).forEach { delete(it) }
        clones.locking(repository) { if (Files.exists(clones.path(repository))) git.run(clones.path(repository), "worktree", "prune") }
    }

    // 서버가 멈췄거나 지우지 못해 남은 것. 이름이 확인마다 달라, 또 지우지 못해도 새 확인은 할 수 있다.
    private fun cleanLeftovers() {
        if (!Files.exists(root)) return
        Files.newDirectoryStream(root).use { it.toList() }.forEach {
            try {
                delete(it)
            } catch (e: IOException) {
                log.warn("남은 확인의 작업 공간을 지우지 못했다: {}, {}", it, e.toString())
            }
        }
    }

    // 저장소의 명령이 쓰기 권한이 없는 폴더를 남길 수 있다(Go의 module cache 등). link는 따라가지 않는다.
    private fun delete(path: Path) {
        if (Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)) {
            path.toFile().apply { setReadable(true); setWritable(true); setExecutable(true) }
            Files.newDirectoryStream(path).use { it.toList() }.forEach { delete(it) }
        }
        Files.deleteIfExists(path)
    }

    private fun worktreePath(id: VerificationId): Path = root.resolve(id.value)

    private fun gitPath(id: VerificationId): Path = root.resolve("${id.value}.git")
}
