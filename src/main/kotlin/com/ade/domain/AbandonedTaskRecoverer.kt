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
    private val projectGate: ProjectGate,
    private val interruptedTaskRecoverer: InterruptedTaskRecoverer,
    private val policy: RecoveryPolicy,
    private val workspaceCleaner: WorkspaceCleaner,
    private val cancelSignals: CancelSignals,
    private val runMetrics: RunMetrics,
    private val transactionTemplate: TransactionTemplate,
    private val clock: Clock,
) {
    // agent가 끝난 뒤의 단계를 저장하지 못한 시도마다 그 횟수. 서버를 다시 켜면 처음부터 센다. recover는 한 번에 thread 하나만 부른다.
    private val notSaved: MutableMap<AttemptId, Int> = mutableMapOf()

    fun recover(): Recovery = Recovery.of(
        taskRepository.find(TaskStatus.RUNNING).mapNotNull { recover(it.id) },
    )

    // worker처럼 신호를 열고 맡는다. 정리한 작업을 바로 다시 맡겨도 작업 공간을 지울 때까지 꺼내지 않는다.
    private fun recover(id: TaskId): Task? {
        var opened: CancelSignal? = null
        var agentEnded = false
        try {
            val moved: Task = transactionTemplate.execute {
                findAbandoned(id)?.let { task ->
                    opened = cancelSignals.open(id)
                    // agent가 끝난 시도의 작업 공간은 다시 맡겼을 때 쓴다.
                    val last: AttemptRecord = taskAttemptRepository.findAll(id).last()
                    agentEnded = last.status != AttemptStatus.RUNNING
                    // 다음 작업을 정리하다 오류가 나도 이것은 세어지게 하나씩 센다.
                    finish(task, last).also { runMetrics.recovered(RecoveryMoment.RUNNING, Recovery.of(listOf(it))) }
                }
            } ?: return null
            // 같은 저장소의 받기나 push가 끝나기를 기다릴 수 있어, 작업을 잠근 채로 지우지 않는다.
            if (!agentEnded) workspaceCleaner.clean(moved)
            return moved
        } finally {
            opened?.let { cancelSignals.close(id, it) }
        }
    }

    private fun findAbandoned(id: TaskId): Task? {
        // 작업을 먼저 잠그고 신호를 나중에 찾는다. 신호는 RUNNING이 보이기 전에 열리고 끝을 저장한 뒤에 닫히므로, 이때 신호가 없으면 맡은 worker가 없다.
        return taskRepository.lock(id)?.takeIf { it.status == TaskStatus.RUNNING && cancelSignals.find(id) == null }
    }

    private fun finish(task: Task, last: AttemptRecord): Task {
        if (last.status != AttemptStatus.RUNNING) {
            if (projectGate.isBlocked(task.repository)) return interruptedTaskRecoverer.stop(task)
            // agent는 끝났고 그 뒤의 단계를 저장하지 못했다. DB가 잠깐 끊긴 것이면 검증부터 이어 가면 된다(TaskClaimer).
            val times: Int = notSaved.merge(last.id, 1, Int::plus) ?: 1
            if (times < policy.maxInterruptions) return taskMover.move(task, TaskStatus.QUEUED)
            // 같은 오류를 되풀이하지 않도록 사람에게 맡긴다.
            notSaved -= last.id
            val reason = "agent가 끝난 뒤의 결과를 저장하지 못했습니다. 다시 맡기면 검증부터 합니다."
            return taskMover.move(task, TaskStatus.FAILED, TaskFailure(FailureCause.RESULT_NOT_SAVED, reason))
        }
        taskAttemptRepository.finishRunning(task.id, AttemptStatus.INTERRUPTED, "실행의 끝을 저장하지 못했습니다.", Instant.now(clock))
        return interruptedTaskRecoverer.requeue(task)
    }
}
