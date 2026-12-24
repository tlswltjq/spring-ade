package com.ade.domain

import com.ade.storage.TaskRepository
import java.time.Clock
import java.time.Instant
import org.springframework.stereotype.Component
import org.springframework.transaction.annotation.Transactional

// 작업을 다음 상태로 옮긴다. 실행하는 사이에 취소를 받은 작업은 어디로 옮기려 했든 CANCELED로 끝낸다. 돌려준 값의 상태를 본다.
// 허용하지 않는 전이와, 그사이 다른 곳에서 상태가 바뀐 작업은 IllegalTaskTransitionException이다.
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
        val running: Boolean = task.status == TaskStatus.RUNNING
        // DB의 상태가 아직 task.status이고 취소를 받지 않았을 때만 바뀐다. 실행 중인 작업은 취소를 받았을 때만 CANCELED가 된다.
        if (!(running && to == TaskStatus.CANCELED) && taskRepository.update(moved, from = task.status)) return moved
        if (running && taskRepository.finishCancel(task.id, moved.updatedAt)) {
            return task.movedTo(TaskStatus.CANCELED, null, null, moved.updatedAt)
        }
        throw IllegalTaskTransitionException(task.id, task.status, to)
    }
}
