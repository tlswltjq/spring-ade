package com.ade.domain

import com.ade.storage.TaskRepository
import java.time.Clock
import java.time.Instant
import org.springframework.stereotype.Component
import org.springframework.transaction.annotation.Transactional

// 작업을 다음 상태로 옮긴다. 허용하지 않는 전이와, 그사이 다른 곳에서 상태가 바뀐 작업은 IllegalTaskTransitionException이다.
@Component
class TaskMover(
    private val taskRepository: TaskRepository,
    private val clock: Clock,
) {
    @Transactional
    fun move(task: Task, to: TaskStatus, failureReason: String? = null, prUrl: String? = null): Task {
        if (!task.status.canMoveTo(to)) {
            throw IllegalTaskTransitionException(task.id, task.status, to)
        }
        val moved: Task = task.movedTo(to, failureReason, prUrl, Instant.now(clock))
        // DB의 상태가 아직 task.status일 때만 바뀐다.
        if (!taskRepository.update(moved, from = task.status)) {
            throw IllegalTaskTransitionException(task.id, task.status, to)
        }
        return moved
    }
}
