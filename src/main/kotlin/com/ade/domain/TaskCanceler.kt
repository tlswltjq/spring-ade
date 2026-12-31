package com.ade.domain

import com.ade.storage.AutoMergeRepository
import com.ade.storage.TaskRepository
import com.ade.storage.TurnRepository
import java.time.Clock
import java.time.Instant
import org.springframework.stereotype.Component
import org.springframework.transaction.support.TransactionTemplate

// 작업을 취소한다. 기다리거나 사람의 답을 기다리는 작업은 바로 CANCELED가 되고, 실행 중인 작업은 취소를 받아 두고 멈추게 한다.
@Component
class TaskCanceler(
    private val taskReader: TaskReader,
    private val taskRepository: TaskRepository,
    private val turnRepository: TurnRepository,
    private val autoMergeRepository: AutoMergeRepository,
    private val taskMover: TaskMover,
    private val cancelSignals: CancelSignals,
    private val transactionTemplate: TransactionTemplate,
    private val clock: Clock,
) {
    fun cancel(id: TaskId): Task {
        val task: Task = taskReader.read(id)
        if (task.status in WAITING) {
            try {
                return taskMover.move(task, TaskStatus.CANCELED)
            } catch (e: IllegalTaskTransitionException) {
                // 그사이 worker가 꺼냈거나 사람이 답했다. 실행 중인 작업으로 취소한다.
            }
        }
        if (!cancelRunning(id)) {
            // 그사이 검증에 실패했거나 한도에 걸려 다시 기다리게 됐거나, 사람에게 물었으면 기다리는 작업으로 취소한다.
            if (taskReader.read(id).status in WAITING) return cancel(id)
            throw TaskNotCancelableException()
        }
        return taskReader.read(id)
    }

    // 실패한 작업을 다시 맡기지 않기로 한다. 이미 그만뒀으면 그대로 두고, 그사이 다시 맡겼으면 TaskNotDismissibleException이다.
    fun dismiss(id: TaskId): Task {
        val task: Task = taskReader.read(id)
        if (task.status == TaskStatus.CANCELED) return task
        if (task.status != TaskStatus.FAILED) throw TaskNotDismissibleException()
        return try {
            checkNotNull(
                transactionTemplate.execute {
                    // 작업에 적힌 때는 실패한 때 그대로다(TaskMover). 그전에 한 Approve로 PR을 병합하지 않게 그만둔 때를 적는다(AutoMergeJudge.isTakenUp).
                    taskMover.move(task, TaskStatus.CANCELED).also { autoMergeRepository.markClosed(id, Instant.now(clock)) }
                },
            )
        } catch (_: IllegalTaskTransitionException) {
            // 그사이 다른 요청이 먼저 옮겼다.
            dismiss(id)
        }
    }

    // 멈춘 작업 때문에 시작하지 못하는 작업을 모두 취소한다. 누르는 때 다시 본다. 이미 취소했거나 그사이 멈춘 작업을 다시 맡겼으면 아무것도 하지 않는다.
    fun cancelBlockedBy(id: TaskId) {
        transactionTemplate.executeWithoutResult {
            // 잠근 동안에는 다시 맡기지 못한다(TaskRetrier).
            taskRepository.lock(id) ?: throw TaskNotFoundException()
            turnRepository.findBlockedBy(id).mapNotNull { taskRepository.lock(it) }.filter { it.status == TaskStatus.QUEUED }.forEach { taskMover.move(it, TaskStatus.CANCELED) }
        }
    }

    // 실행 중인 작업의 취소를 받고 멈추게 한다. 실행 중이 아니거나 push를 시작했으면 false다.
    fun cancelRunning(id: TaskId): Boolean {
        var signal: CancelSignal? = null
        val requested: Boolean = checkNotNull(
            transactionTemplate.execute {
                // 취소를 저장하면 커밋할 때까지 작업의 행이 잠긴다. 그동안 실행이 끝나거나 바뀌지 않으므로, 이때 찾은 것이 취소한 그 실행의 신호다.
                taskRepository.requestCancel(id, Instant.now(clock)).also { if (it) signal = cancelSignals.find(id) }
            },
        )
        // 신호가 없는데 RUNNING이면 멈출 worker가 없다(DB 오류로 끝을 저장하지 못했다). 버려진 작업을 정리할 때 CANCELED로 끝난다(AbandonedTaskRecoverer).
        // 저장이 끝난 뒤에 보낸다. 신호를 받은 worker가 작업을 끝낼 때 DB에 취소가 있어야 CANCELED가 된다.
        signal?.send()
        return requested
    }

    // 실행 중인 작업의 취소를 이제부터 받지 않는다. 이미 받았으면 false다.
    fun close(task: Task): Boolean = checkNotNull(transactionTemplate.execute { taskRepository.closeCancel(task.id) })

    companion object {
        private val WAITING: Set<TaskStatus> = setOf(TaskStatus.QUEUED, TaskStatus.ASKED)
    }
}
