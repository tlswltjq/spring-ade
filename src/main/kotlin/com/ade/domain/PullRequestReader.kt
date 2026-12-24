package com.ade.domain

import com.ade.storage.PullRequestRepository
import org.springframework.stereotype.Component

// 작업이 연 PR을 읽는다.
@Component
class PullRequestReader(
    private val pullRequestRepository: PullRequestRepository,
) {
    // 아직 열지 않았으면 null이다.
    fun find(id: TaskId): PullRequest? = pullRequestRepository.find(id)
}
