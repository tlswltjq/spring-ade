package com.ade.domain

import com.ade.storage.PullRequestRepository
import java.time.Clock
import java.time.Instant
import org.springframework.stereotype.Component
import org.springframework.transaction.annotation.Transactional

// 작업이 연 PR을 적고 작업을 PR_OPENED로 옮긴다. 이제부터 PullRequestTracker가 따라간다.
@Component
class PullRequestLinker(
    private val pullRequestRepository: PullRequestRepository,
    private val taskMover: TaskMover,
    private val clock: Clock,
) {
    // 그사이 취소를 받았으면 CANCELED로 끝나고 PR은 적지 않는다.
    @Transactional
    fun link(task: Task, prUrl: String): Task {
        val moved: Task = taskMover.move(task, TaskStatus.PR_OPENED, prUrl = prUrl)
        if (moved.status == TaskStatus.PR_OPENED) pullRequestRepository.append(PullRequest.opened(task.id, prUrl, Instant.now(clock)))
        return moved
    }
}
