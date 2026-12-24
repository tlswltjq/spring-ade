package com.ade.domain

import com.ade.storage.TaskAttemptRepository
import com.ade.storage.TaskRepository
import java.time.Clock
import java.time.Instant
import org.springframework.stereotype.Component
import org.springframework.transaction.annotation.Transactional
import org.springframework.transaction.support.TransactionTemplate

// 실행이 끊겨 RUNNING으로 남은 작업을 다시 기다리게 한다. 어디부터 이어 갈지는 꺼낼 때 시도를 보고 정한다(TaskClaimer).
// PUSHED는 건드리지 않는다. PR만 열면 된다(PullRequestOpener).
@Component
class InterruptedTaskRecoverer(
    private val taskRepository: TaskRepository,
    private val taskAttemptRepository: TaskAttemptRepository,
    private val taskMover: TaskMover,
    private val cancelSignals: CancelSignals,
    private val policy: RecoveryPolicy,
    private val transactionTemplate: TransactionTemplate,
    private val clock: Clock,
) {
    // 서버를 켤 때 부른다. RUNNING인 것은 모두 서버가 멈출 때 끊긴 것이다.
    @Transactional
    fun recover(): Recovery {
        taskAttemptRepository.finishRunning(AttemptStatus.INTERRUPTED, "실행 중에 서버가 멈췄습니다.", Instant.now(clock))
        return Recovery.of(taskRepository.find(TaskStatus.RUNNING).map { requeue(it) })
    }

    // 서버가 도는 중에 부른다. DB 오류로 실행의 끝을 저장하지 못한 시도를 정리한다. 그대로 두면 자원의 자리를 계속 차지한다.
    fun recoverAbandoned(): Recovery {
        // 시도를 먼저 읽고 신호를 나중에 찾는다. 신호는 시도가 보이기 전에 열리고 끝을 저장한 뒤에 닫히므로, 신호가 없으면 실행하는 worker가 없다.
        val abandoned: List<RunningAttempt> = taskAttemptRepository.findRunning().filter { cancelSignals.find(it.taskId) == null }
        return Recovery.of(
            abandoned.mapNotNull { attempt ->
                try {
                    transactionTemplate.execute { requeueAbandoned(attempt) }
                } catch (e: IllegalTaskTransitionException) {
                    // 그사이 취소로 끝났다.
                    null
                }
            },
        )
    }

    // 취소(TaskCanceler)와 같은 순서로 작업을 먼저, 시도를 나중에 바꾼다. 순서가 다르면 서로 기다린다.
    private fun requeueAbandoned(attempt: RunningAttempt): Task? {
        val task: Task = taskRepository.find(attempt.taskId)?.takeIf { it.status == TaskStatus.RUNNING } ?: return null
        val moved: Task = requeue(task)
        // 시도를 읽은 뒤에 끝을 저장했으면 정리할 것이 아니다. 예외를 던져 작업도 되돌린다.
        if (!taskAttemptRepository.interrupt(attempt.id, "실행의 끝을 저장하지 못했습니다.", Instant.now(clock))) {
            throw IllegalTaskTransitionException(task.id, task.status, moved.status)
        }
        return moved
    }

    private fun requeue(task: Task): Task {
        // RUNNING으로 남은 시도도 끊긴 것이다.
        val interruptions: Int = taskAttemptRepository.findAll(task.id)
            .takeLastWhile { it.status == AttemptStatus.INTERRUPTED || it.status == AttemptStatus.RUNNING }.size
        // 이 작업이 서버를 멈추게 한 것일 수 있다. 끝없이 되풀이하지 않는다.
        return if (interruptions >= policy.maxInterruptions) {
            taskMover.move(task, TaskStatus.FAILED, failureReason = "agent를 실행하는 중에 연달아 ${policy.maxInterruptions}번 끊겼습니다. 서버가 멈췄거나 실행의 끝을 저장하지 못했습니다.")
        } else {
            taskMover.move(task, TaskStatus.QUEUED)
        }
    }
}

// 실행 중인 시도.
class RunningAttempt(
    val id: AttemptId,
    val taskId: TaskId,
)

// 설정 ade.worker에서 만든다(AdeConfiguration).
class RecoveryPolicy(
    // agent를 실행하는 중에 서버가 연달아 이만큼 멈춘 작업은 더 실행하지 않는다.
    val maxInterruptions: Int,
) {
    init {
        require(maxInterruptions > 0) { "ade.worker.max-interruptions는 0보다 커야 합니다." }
    }
}

class Recovery(
    // 다시 기다리게 한 작업의 수.
    val resumed: Int,
    // 너무 여러 번 끊겨 FAILED로 끝낸 작업의 수.
    val failed: Int,
    // 멈추기 전에 취소를 받아 CANCELED로 끝낸 작업의 수.
    val canceled: Int,
) {
    val isEmpty: Boolean get() = resumed + failed + canceled == 0

    companion object {
        // 멈추기 전에 취소를 받은 작업은 어디로 옮기려 했든 CANCELED다.
        fun of(moved: List<Task>): Recovery = Recovery(
            resumed = moved.count { it.status == TaskStatus.QUEUED },
            failed = moved.count { it.status == TaskStatus.FAILED },
            canceled = moved.count { it.status == TaskStatus.CANCELED },
        )
    }
}
