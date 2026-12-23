package com.ade.domain

import com.ade.ConditionalOnWorker
import com.ade.storage.TaskRepository
import java.time.Clock
import java.time.Duration
import java.time.Instant
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Component

// push한 뒤 PR의 주소를 저장하지 못한 작업(PUSHED)을 끝낸다. PR을 여는 중에 서버가 멈췄거나 GitHub의 응답을 받지 못한 것이다.
// 작업을 실행하는 thread에서 부른다. 그래서 여기서 찾은 PUSHED는 지금 PR을 여는 중인 작업이 아니다.
@Component
@ConditionalOnWorker
class PushedTaskSettler(
    private val taskRepository: TaskRepository,
    private val pullRequests: PullRequests,
    private val taskMover: TaskMover,
    private val clock: Clock,
) {
    private val log: Logger = LoggerFactory.getLogger(javaClass)

    fun settle() = taskRepository.findPushed().forEach { task ->
        try {
            settle(task)
        } catch (e: Exception) {
            rethrowIfInterrupted(e)
            // PUSHED로 두고 다음 회차에 다시 찾는다.
            log.warn("GitHub에서 PR을 찾지 못했다. 나중에 다시 찾는다: task={}", task.id.value, e)
        }
    }

    private fun settle(task: Task) {
        val prUrl: String? = pullRequests.find(task)
        if (prUrl != null) {
            taskMover.move(task, TaskStatus.PR_OPENED, prUrl = prUrl)
        } else if (task.updatedAt.isBefore(Instant.now(clock).minus(GRACE))) {
            taskMover.move(task, TaskStatus.FAILED, failureReason = "PR을 열지 못했습니다. 변경은 branch ${task.branchName}에 push되어 있습니다.")
        }
    }

    companion object {
        // 응답을 받지 못한 요청을 GitHub가 뒤늦게 처리할 수 있다. push하고 이만큼 지나기 전에는 PR이 없다고 정하지 않는다.
        private val GRACE: Duration = Duration.ofMinutes(5)
    }
}
