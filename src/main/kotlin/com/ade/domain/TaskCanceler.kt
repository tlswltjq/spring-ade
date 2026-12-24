package com.ade.domain

import com.ade.storage.TaskAttemptRepository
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
    private val taskAttemptRepository: TaskAttemptRepository,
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
        // 여기까지 왔으면 RUNNING이 된 적이 있어 신호가 열려 있다. 저장하기 전에 찾아 둔다.
        // 나중에 찾으면 그사이 끝나고 다시 맡겨진 다음 실행을 멈출 수 있다.
        val signal: CancelSignal? = cancelSignals.find(id)
        // 저장이 끝난 뒤에 신호를 보낸다. 신호를 받은 worker가 작업을 끝낼 때 DB에 취소가 있어야 CANCELED가 된다.
        val requested: Boolean = checkNotNull(transactionTemplate.execute { taskRepository.requestCancel(id, Instant.now(clock)) })
        if (!requested) throw TaskNotCancelableException()
        signal?.send()
        // 신호는 끝난 상태를 저장한 뒤에 닫힌다. 열린 신호가 없는데 아직 RUNNING이면 멈출 worker가 없다(DB 오류로 끝을 저장하지 못했다).
        if (cancelSignals.find(id) == null) {
            finishAbandoned(id)
        }
        return taskReader.read(id)
    }

    // 시도도 RUNNING으로 남아 있을 수 있다. 함께 끝내지 않으면 다시 맡겼을 때 새 시도를 만들지 못한다.
    private fun finishAbandoned(id: TaskId) = transactionTemplate.executeWithoutResult {
        val now: Instant = Instant.now(clock)
        if (taskRepository.finishCancel(id, now)) {
            taskAttemptRepository.finishRunning(id, AttemptStatus.CANCELED, "실행의 끝을 저장하지 못한 작업을 취소했습니다.", now)
        }
    }

    // 실행 중인 작업의 취소를 이제부터 받지 않는다. 이미 받았으면 false다.
    fun close(task: Task): Boolean = checkNotNull(transactionTemplate.execute { taskRepository.closeCancel(task.id) })
}
