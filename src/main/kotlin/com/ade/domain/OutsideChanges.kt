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

    // 규칙으로는 사람이 볼 PR이면 그 까닭 모두. 앞에서 물으며 알린 것은 뒤에 적는다.
    // 판정만 하면 승인 없이 병합하는 PR이 없어 범위를 보지 않는다.
    fun findRuleProblems(candidate: MergeCandidate, files: List<ChangedFile> = read(candidate)): List<RuleProblem> = with(AutoMergeRules(candidate.policy)) {
        findProblems(files, known = candidate.question?.told.orEmpty()) + listOfNotNull(if (candidate.policy.outside == OutsideReview.MERGE) findOutOfScope(files) else null)
    }
}
