package com.ade.storage

import com.ade.ConditionalOnWorker
import com.ade.domain.GitHubUnavailableException
import com.ade.domain.RepositoryRef
import com.ade.domain.RevertBranches
import com.ade.domain.RevertPush
import com.ade.domain.TaskPreparationException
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
        val fetched: String = try {
            clones.fetch(repository, baseBranch)
        } catch (e: TaskPreparationException) {
            if (e.cause is CommandTimeoutException) throw GitHubUnavailableException(e.message.orEmpty(), cause = e)
            throw e
        }
        val base: String = clones.git.run(clone, "rev-parse", fetched).trim()
        // 모르는 option을 넣은 git은 129로 끝나 서버를 멈추는 신호와 가릴 수 없다. 먼저 본다.
        val version: MatchResult? = VERSION.find(clones.git.run(clone, "version"))
        val (major: Int, minor: Int) = version?.destructured?.toList()?.map { it.toInt() } ?: listOf(0, 0)
        if (major * 100 + minor < 240) return@locking RevertPush.Failed("ADE 서버의 git이 2.40보다 낮습니다.")
        // 병합 commit의 첫 부모가 병합하기 전의 기준 branch다. 하나로 합친(squash) commit도 같다.
        // 병합한 뒤에서 앞으로 가는 변경을 지금의 기준 branch에 합친다. git revert와 같은 계산이다.
        val merged: CommandOutput = try {
            clones.git.runBounded(
                clone, "-c", "core.quotePath=false", "merge-tree", "--write-tree", "--no-messages", "--name-only", "--merge-base=$mergeCommit", base, "$mergeCommit^1",
                maxBytes = MAX_OUTPUT_BYTES, successCodes = setOf(0, CONFLICTED),
                // 없는 commit을 넣어도 1로 끝날 때가 있다. 그때는 tree를 적지 않는다.
            ).also { check(it.text.isNotBlank()) { it.errors } }
        } catch (e: IllegalStateException) {
            // 다시 해도 같다. 예: 기준 branch를 force push해 그 commit이 없어졌다.
            log.warn("되돌린 것을 계산하지 못했다: repo={}, commit={}", repository.name, mergeCommit, e)
            return@locking RevertPush.Failed("git이 되돌린 내용을 계산하지 못했습니다.")
        }
        // 첫 줄은 합친 tree, 그 뒤는 충돌한 파일의 이름이다. 폴더의 이름이 바뀐 충돌은 파일의 이름이 없다.
        val lines: List<String> = merged.text.lines().filter { it.isNotBlank() }
        if (merged.exitCode != 0) return@locking RevertPush.Failed("그 뒤에 병합한 것과 충돌합니다${lines.drop(1).ifEmpty { null }?.joinToString(prefix = "(", postfix = ")", limit = MAX_NAMES) { "`$it`" }.orEmpty()}.")
        val tree: String = lines.first()
        if (tree == clones.git.run(clone, "rev-parse", "$base^{tree}").trim()) return@locking RevertPush.Failed("이미 되돌려져 있습니다.")
        val commit: String = clones.git.run(clone, *AUTHOR, "commit-tree", tree, "-p", base, input = message).trim()
        try {
            clones.runRemote(repository, "push", "--quiet", "--no-verify", "--recurse-submodules=no", "origin", "+$commit:refs/heads/$branch")
        } catch (e: IllegalStateException) {
            // GitHub에 닿지 않았거나 잠시 받지 못했다. 나중에 다시 한다.
            if (e is CommandTimeoutException || clones.isOutage(e) || GitWorkspaceManager.REMOTE_FAILURE.containsMatchIn(e.message.orEmpty())) throw GitHubUnavailableException(e.message.orEmpty(), cause = e)
            log.warn("되돌리는 branch를 push하지 못했다: repo={}, branch={}", repository.name, branch, e)
            return@locking RevertPush.Failed("GitHub가 `$branch`에 push하는 것을 거절했습니다.")
        }
        RevertPush.Pushed
    }

    companion object {
        private val AUTHOR: Array<String> = arrayOf("-c", "user.name=spring-ade", "-c", "user.email=$SERVER_EMAIL")
        private val VERSION = Regex("(\\d+)\\.(\\d+)")

        // git merge-tree가 충돌했을 때의 exit code.
        private const val CONFLICTED = 1
        private const val MAX_OUTPUT_BYTES = 1_000_000
        private const val MAX_NAMES = 5
    }
}
