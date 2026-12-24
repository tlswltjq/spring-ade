package com.ade.domain

import com.ade.ConditionalOnWorker
import org.springframework.stereotype.Component

// CI 실패를 고칠 PR이 아직 열려 있는지 GitHub에서 확인한다. 1분마다 읽어 둔 것(PullRequestTracker)은 늦을 수 있다.
@Component
@ConditionalOnWorker
class FixGuard(
    private val pullRequestReader: PullRequestReader,
    private val pullRequests: PullRequests,
) {
    // 끝났으면 FixDroppedException이다.
    fun requireOpen(task: Task) {
        val number: Int = checkNotNull(pullRequestReader.find(task.id)) { "PR이 없는 작업입니다: ${task.id.value}" }.number
        if (pullRequests.read(task.repo, number).state != PullRequestState.OPEN) throw FixDroppedException("PR이 끝나 고치지 않았습니다.")
    }
}
