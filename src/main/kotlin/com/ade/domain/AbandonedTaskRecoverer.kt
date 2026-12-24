package com.ade.domain

import com.ade.ConditionalOnWorker
import com.ade.storage.TaskAttemptRepository
import com.ade.storage.TaskRepository
import java.time.Clock
import java.time.Instant
import org.springframework.stereotype.Component
import org.springframework.transaction.support.TransactionTemplate

// 서버가 도는 중에, 맡은 worker가 없는데 RUNNING으로 남은 작업을 정리한다. DB 오류로 실행의 끝을 저장하지 못하면 생긴다.
// 그대로 두면 자원의 자리를 계속 차지한다.
@Component
@ConditionalOnWorker
class AbandonedTaskRecoverer(
    private val taskRepository: TaskRepository,
    private val taskAttemptRepository: TaskAttemptRepository,
    private val taskMover: TaskMover,
    private val interruptedTaskRecoverer: InterruptedTaskRecoverer,
    private val workspaceCleaner: WorkspaceCleaner,
    private val cancelSignals: CancelSignals,
    private val transactionTemplate: TransactionTemplate,
    private val clock: Clock,
) {
    fun recover(): Recovery = Recovery.of(
        taskRepository.find(TaskStatus.RUNNING).mapNotNull { running -> transactionTemplate.execute { recover(running.id) } },
    )

    private fun recover(id: TaskId): Task? {
        // 작업을 먼저 잠그고 신호를 나중에 찾는다. 신호는 RUNNING이 보이기 전에 열리고 끝을 저장한 뒤에 닫히므로, 이때 신호가 없으면 맡은 worker가 없다.
        val task: Task = taskRepository.lock(id)?.takeIf { it.status == TaskStatus.RUNNING && cancelSignals.find(id) == null } ?: return null
        if (taskAttemptRepository.findAll(id).last().status != AttemptStatus.RUNNING) {
            // agent는 끝났고 그 뒤의 단계를 저장하지 못했다. 같은 오류를 되풀이하지 않도록 사람에게 맡긴다.
            return taskMover.move(task, TaskStatus.FAILED, failureReason = "agent가 끝난 뒤의 결과를 저장하지 못했습니다. 다시 맡기면 검증부터 합니다.")
        }
        taskAttemptRepository.finishRunning(id, AttemptStatus.INTERRUPTED, "실행의 끝을 저장하지 못했습니다.", Instant.now(clock))
        val moved: Task = interruptedTaskRecoverer.requeue(task)
        // 다시 맡긴 작업의 것을 지우지 않게, 끝난 것이 보이기 전에 지운다.
        if (moved.status != TaskStatus.QUEUED) workspaceCleaner.clean(moved)
        return moved
    }
}
