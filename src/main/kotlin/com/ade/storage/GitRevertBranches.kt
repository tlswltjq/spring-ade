package com.ade.storage

import com.ade.ConditionalOnWorker
import com.ade.domain.GitHubUnavailableException
import com.ade.domain.RepositoryRef
import com.ade.domain.RevertBranches
import com.ade.domain.RevertPush
import java.nio.file.Path
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Component

// clone 안에서 만든다. 파일을 꺼내지 않아 작업 공간이 필요 없다.
@Component
@ConditionalOnWorker
class GitRevertBranches(
    private val clones: GitClones,
) : RevertBranches {
    private val log: Logger = LoggerFactory.getLogger(javaClass)

    override fun push(repository: RepositoryRef, baseBranch: String, mergeCommit: String, branch: String, message: String): RevertPush = clones.locking(repository) {
        val clone: Path = clones.path(repository)
        val base: String = clones.git.run(clone, "rev-parse", clones.fetch(repository, baseBranch)).trim()
        // 병합 commit의 첫 부모가 병합하기 전의 기준 branch다. 하나로 합친(squash) commit도 같다.
        // 병합한 뒤에서 앞으로 가는 변경을 지금의 기준 branch에 합친다. git revert와 같은 계산이다.
        val merged: CommandOutput = try {
            clones.git.runBounded(
                clone, "-c", "core.quotePath=false", "merge-tree", "--write-tree", "--no-messages", "--name-only", "--merge-base=$mergeCommit", base, "$mergeCommit^1", maxBytes = MAX_OUTPUT_BYTES, successCodes = setOf(0, 1),
            )
        } catch (e: IllegalStateException) {
            // 다시 해도 같다. 이 option은 git 2.40부터 있다.
            log.warn("되돌린 것을 계산하지 못했다: repo={}, commit={}", repository.name, mergeCommit, e)
            return@locking RevertPush.Failed("ADE 서버의 git이 계산하지 못했습니다. git이 2.40 이상인지 확인합니다.")
        }
        // 첫 줄은 합친 tree, 그 뒤는 충돌한 파일의 이름이다.
        val lines: List<String> = merged.text.lines().filter { it.isNotBlank() }
        val tree: String = lines.first()
        if (lines.size > 1) return@locking RevertPush.Failed("그 뒤에 병합한 것과 충돌합니다(${lines.drop(1).joinToString(limit = MAX_NAMES) { "`$it`" }}).")
        if (tree == clones.git.run(clone, "rev-parse", "$base^{tree}").trim()) return@locking RevertPush.Failed("이미 되돌려져 있습니다.")
        val commit: String = clones.git.run(clone, *AUTHOR, "commit-tree", tree, "-p", base, input = message).trim()
        try {
            clones.runRemote(repository, "push", "--quiet", "--no-verify", "--recurse-submodules=no", "origin", "+$commit:refs/heads/$branch")
        } catch (e: IllegalStateException) {
            if (clones.isOutage(e)) throw GitHubUnavailableException(e.message.orEmpty(), cause = e)
            log.warn("되돌리는 branch를 push하지 못했다: repo={}, branch={}", repository.name, branch, e)
            return@locking RevertPush.Failed("GitHub가 `$branch`에 push하는 것을 거절했습니다.")
        }
        RevertPush.Pushed
    }

    companion object {
        private val AUTHOR: Array<String> = arrayOf("-c", "user.name=spring-ade", "-c", "user.email=$SERVER_EMAIL")
        private const val MAX_OUTPUT_BYTES = 1_000_000
        private const val MAX_NAMES = 5
    }
}
