package com.ade.domain

import com.ade.ConditionalOnWorker
import com.ade.storage.AutoMergeRepository
import org.springframework.stereotype.Component

// 고치거나 리뷰할 PR이 아직 열려 있는지 GitHub에서 확인한다. 1분마다 읽어 둔 것(PullRequestTracker)은 늦을 수 있다.
@Component
@ConditionalOnWorker
class FixGuard(
    private val pullRequestReader: PullRequestReader,
    private val pullRequests: PullRequests,
    private val autoMergeRepository: AutoMergeRepository,
) {
    // 끝났으면 FixDroppedException이다. 리뷰하거나 리뷰의 지적을 고치는 일이면 그사이 PR을 리뷰하지 않기로 했을 때도 그렇다.
    fun requireOpen(task: Task, fix: TaskFix) {
        if ((fix.cause is FixCause.MergeReview || fix.cause is FixCause.Findings) && task.projectId?.let { autoMergeRepository.findPolicy(it).mode } == ReviewMode.OFF) throw FixDroppedException("PR을 리뷰하지 않도록 설정이 변경되어 중단했습니다.")
        val number: Int = checkNotNull(pullRequestReader.find(task.id)) { "PR이 없는 작업입니다: ${task.id.value}" }.number
        if (pullRequests.read(task.repository, number).state != PullRequestState.OPEN) throw FixDroppedException("PR이 이미 병합되거나 닫혀 수정하지 않았습니다.")
    }
}
