package com.ade.domain

import com.ade.storage.TaskAttemptRepository
import com.ade.storage.TaskRepository
import java.time.Clock
import java.time.Instant
import org.springframework.stereotype.Component
import org.springframework.transaction.annotation.Transactional

// 서버가 멈출 때 RUNNING이던 작업을 다시 기다리게 한다. 어디부터 이어 갈지는 꺼낼 때 시도를 보고 정한다(TaskClaimer).
// PUSHED는 건드리지 않는다. PR만 열면 된다(PullRequestOpener).
@Component
class InterruptedTaskRecoverer(
    private val taskRepository: TaskRepository,
    private val taskAttemptRepository: TaskAttemptRepository,
    private val taskMover: TaskMover,
    private val policy: RecoveryPolicy,
    private val clock: Clock,
) {
    @Transactional
    fun recover(): Recovery {
        taskAttemptRepository.finishRunning(AttemptStatus.INTERRUPTED, "실행 중에 서버가 멈췄습니다.", Instant.now(clock))
        val (exhausted: List<Task>, resumable: List<Task>) = taskRepository.find(TaskStatus.RUNNING).partition { task ->
            taskAttemptRepository.findAll(task.id).takeLastWhile { it.status == AttemptStatus.INTERRUPTED }.size >= policy.maxInterruptions
        }
        // 이 작업이 서버를 멈추게 한 것일 수 있다. 끝없이 되풀이하지 않는다.
        val failed: List<Task> = exhausted.map { taskMover.move(it, TaskStatus.FAILED, failureReason = "agent를 실행하는 중에 서버가 연달아 ${policy.maxInterruptions}번 멈췄습니다.") }
        val moved: List<Task> = failed + resumable.map { taskMover.move(it, TaskStatus.QUEUED) }
        // 멈추기 전에 취소를 받은 작업은 어느 쪽이든 CANCELED가 된다.
        return Recovery(
            resumed = moved.count { it.status == TaskStatus.QUEUED },
            failed = moved.count { it.status == TaskStatus.FAILED },
            canceled = moved.count { it.status == TaskStatus.CANCELED },
        )
    }
}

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
)
