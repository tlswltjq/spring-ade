package com.ade.domain

import com.ade.storage.TaskRepository
import java.time.Clock
import java.time.Instant
import org.springframework.stereotype.Component
import org.springframework.transaction.support.TransactionTemplate

// 작업을 취소한다. 기다리는 작업은 바로 CANCELED가 되고, 실행 중인 작업은 취소를 받아 두고 멈추게 한다.
@Component
class TaskCanceler(
    private val taskReader: TaskReader,
    private val taskRepository: TaskRepository,
    private val taskMover: TaskMover,
    private val cancelSignals: CancelSignals,
    private val transactionTemplate: TransactionTemplate,
    private val clock: Clock,
) {
    fun cancel(id: TaskId): Task {
        val task: Task = taskReader.read(id)
        if (task.status == TaskStatus.QUEUED) {
            try {
                return taskMover.move(task, TaskStatus.CANCELED)
            } catch (e: IllegalTaskTransitionException) {
                // 그사이 worker가 꺼냈다. 실행 중인 작업으로 취소한다.
            }
        }
        // 신호는 RUNNING이 보이기 전에 열린다. 저장하기 전에 찾아 둔다.
        // 나중에 찾으면 그사이 끝나고 다시 맡겨진 다음 실행을 멈출 수 있다.
        val signal: CancelSignal? = cancelSignals.find(id)
        // 저장이 끝난 뒤에 신호를 보낸다. 신호를 받은 worker가 작업을 끝낼 때 DB에 취소가 있어야 CANCELED가 된다.
        val requested: Boolean = checkNotNull(transactionTemplate.execute { taskRepository.requestCancel(id, Instant.now(clock)) })
        if (!requested) {
            // 그사이 한도에 걸려 다시 기다리게 됐으면 기다리는 작업으로 취소한다.
            if (taskReader.read(id).status == TaskStatus.QUEUED) return cancel(id)
            throw TaskNotCancelableException()
        }
        // 신호가 없는데 RUNNING이면 멈출 worker가 없다(DB 오류로 끝을 저장하지 못했다). 버려진 작업을 정리할 때 CANCELED로 끝난다(AbandonedTaskRecoverer).
        signal?.send()
        return taskReader.read(id)
    }

    // 실행 중인 작업의 취소를 이제부터 받지 않는다. 이미 받았으면 false다.
    fun close(task: Task): Boolean = checkNotNull(transactionTemplate.execute { taskRepository.closeCancel(task.id) })
}
