package com.ade.storage

import com.ade.ConditionalOnWorker
import com.ade.domain.BaseMerges
import com.ade.domain.Task
import java.nio.file.Path
import org.springframework.stereotype.Component

// clone(GitClones) 안에서 git merge-tree로 다시 합쳐 본다. 작업 공간도 branch도 바꾸지 않고, 저장소의 코드나 hook을 실행하지 않는다.
@Component
@ConditionalOnWorker
class GitBaseMerges(
    private val clones: GitClones,
) : BaseMerges {
    private val git: CommandLine = clones.git

    override fun isOnlyBase(task: Task, number: Int, from: String, to: String): Boolean = clones.locking(task.repository) {
        clones.fetchPullRequest(task.repository, number)
        val base: String = clones.fetch(task.repository, task.baseBranch)
        clones.canMergeTrees() && follows(clones.path(task.repository), base, from, to)
    }

    // to에서 첫째 부모를 따라 from까지 간다. 아무것도 바꾸지 않은 commit은 지나친다.
    private fun follows(clone: Path, base: String, from: String, to: String): Boolean {
        val original: List<String> = parentsOf(clone, from)
        var commit: String = to
        repeat(MAX_MERGES) {
            val parents: List<String> = parentsOf(clone, commit)
            // 코드는 그대로 두고 commit만 다시 썼다(git commit --amend).
            if (parents.isNotEmpty() && parents == original && treeOf(clone, commit) == treeOf(clone, from)) return true
            val isSame: Boolean = when (parents.size) {
                1 -> treeOf(clone, commit) == treeOf(clone, parents.single())
                2 -> isOnBase(clone, parents[1], base) && isClean(clone, commit, parents)
                else -> false
            }
            if (!isSame) return false
            commit = parents[0]
            if (commit == from) return true
        }
        return false
    }

    // "<commit> <부모>..."로 답한다. 받는 사이에 force push해 없는 commit이면 비어 있다.
    private fun parentsOf(clone: Path, commit: String): List<String> =
        git.runBounded(clone, "rev-list", "--parents", "--max-count=1", commit, "--", maxBytes = MAX_BYTES, successCodes = setOf(0, MISSING)).text.trim().split(' ').drop(1)

    // 기준 branch에 이미 들어간 commit을 합쳤는지. 아니면 리뷰하지 않은 코드가 함께 들어온다.
    private fun isOnBase(clone: Path, commit: String, base: String): Boolean =
        git.runBounded(clone, "rev-list", "--count", "--max-count=1", commit, "^$base", "--", maxBytes = MAX_BYTES, successCodes = setOf(0, MISSING)).text.trim() == "0"

    private fun isClean(clone: Path, commit: String, parents: List<String>): Boolean {
        val merged: CommandOutput = git.runBounded(clone, "merge-tree", "--write-tree", "--no-messages", parents[0], parents[1], maxBytes = MAX_BYTES, successCodes = setOf(0, CONFLICTED, MISSING))
        return merged.text.trim() == treeOf(clone, commit)
    }

    private fun treeOf(clone: Path, commit: String): String = git.run(clone, "rev-parse", "$commit^{tree}").trim()

    companion object {
        // 이보다 많이 합쳤으면 바뀐 것으로 본다.
        private const val MAX_MERGES = 20
        private const val MAX_BYTES = 64 * 1024

        // git merge-tree가 충돌했을 때의 exit code. 그때의 출력에는 충돌한 파일도 있어 tree와 같지 않다.
        private const val CONFLICTED = 1
        // 없는 commit이거나, 공통 조상이 없어 합칠 수 없다.
        private const val MISSING = 128
    }
}
