package com.ade.domain

import com.ade.ConditionalOnWorker
import org.springframework.stereotype.Component

// 밖에서 연 PR이 바꾼 파일을 읽고 자동 병합의 규칙에 견준다.
@Component
@ConditionalOnWorker
class OutsideChanges(
    private val pullRequests: PullRequests,
) {
    // 지금의 commit에서 바뀐 것. 읽는 사이에 PR에 새 commit이 더해져도 섞이지 않는다.
    fun read(candidate: MergeCandidate): List<ChangedFile> = with(candidate) { pullRequests.findChanges(repository, task.baseBranch, head) }

    // 규칙으로는 사람이 볼 PR이면 그 까닭.
    fun findRuleProblem(candidate: MergeCandidate, files: List<ChangedFile> = read(candidate)): String? =
        with(AutoMergeRules(candidate.policy)) { listOfNotNull(findBlocker(files), findDoubt(files)) }.joinToString(" ").ifEmpty { null }

    // 깊은 리뷰로 풀리지 않는 것이 있는지.
    fun isBlocked(candidate: MergeCandidate, files: List<ChangedFile>): Boolean = AutoMergeRules(candidate.policy).findBlocker(files) != null
}
