package com.ade.domain

import com.ade.storage.CheckProgressRepository
import com.ade.storage.RestorationRepository
import com.ade.storage.TaskAttemptRepository
import com.ade.storage.TaskRepository
import java.time.Clock
import java.time.Duration
import java.time.Instant
import org.springframework.stereotype.Component
import org.springframework.transaction.annotation.Transactional

// 실행이 끊겨 RUNNING으로 남은 작업을 다시 기다리게 한다. 어디부터 이어 갈지는 꺼낼 때 시도를 보고 정한다(TaskClaimer).
// PUSHED는 건드리지 않는다. PR만 열면 된다(PullRequestOpener).
@Component
class InterruptedTaskRecoverer(
    private val taskRepository: TaskRepository,
    private val taskAttemptRepository: TaskAttemptRepository,
    private val restorationRepository: RestorationRepository,
    private val checkProgressRepository: CheckProgressRepository,
    private val taskMover: TaskMover,
    private val projectGate: ProjectGate,
    private val policy: RecoveryPolicy,
    private val runMetrics: RunMetrics,
    private val clock: Clock,
) {
    // 서버를 켤 때 부른다. RUNNING인 것은 모두 서버가 멈출 때 끊긴 것이다.
    @Transactional
    fun recover(): Recovery {
        taskAttemptRepository.finishRunning(AttemptStatus.INTERRUPTED, AgentResult.SERVER_STOPPED, Instant.now(clock))
        checkProgressRepository.deleteAll()
        // 백업에서 되살린 것은 끊긴 횟수를 세지 않는다. 그사이 PR을 열었는지부터 확인한다(RestorationSettler).
        val restored: Boolean = !restorationRepository.isSettled()
        val moved: List<Task> = taskRepository.find(TaskStatus.RUNNING).map { if (restored) taskMover.move(it, TaskStatus.QUEUED) else requeue(it) }
        return Recovery.of(moved).also { runMetrics.recovered(RecoveryMoment.STARTUP, it) }
    }

    // 부르는 쪽이 연 트랜잭션 안에서 부른다.
    fun requeue(task: Task): Task {
        if (projectGate.isBlocked(task.repository)) return stop(task)
        // RUNNING으로 남은 시도도 끊긴 것이다.
        val interruptions: Int = taskAttemptRepository.findAll(task.id)
            .takeLastWhile { it.status == AttemptStatus.INTERRUPTED || it.status == AttemptStatus.RUNNING }.size
        // 이 작업이 서버를 멈추게 한 것일 수 있다. 끝없이 되풀이하지 않는다.
        return if (interruptions >= policy.maxInterruptions) {
            val reason = "에이전트를 실행하는 중에 연달아 ${policy.maxInterruptions}번 끊겼습니다. 서버가 멈췄거나 실행의 끝을 저장하지 못했습니다."
            taskMover.move(task, TaskStatus.FAILED, TaskFailure(FailureCause.INTERRUPTED, reason))
        } else {
            taskMover.move(task, TaskStatus.QUEUED)
        }
    }

    // 막힌 프로젝트의 작업은 이어 가지 않는다. 권한을 되찾은 뒤에 사람이 다시 맡긴다. 취소를 받은 것은 CANCELED로 끝난다(TaskMover).
    fun stop(task: Task): Task = taskMover.move(task, TaskStatus.FAILED, TaskFailure(FailureCause.PROJECT_BLOCKED, ProjectBlockedException.REASON))
}

// 설정 ade.worker에서 만든다(AdeConfiguration).
class RecoveryPolicy(
    // agent를 실행하는 중에 서버가 연달아 이만큼 멈춘 작업은 더 실행하지 않는다.
    val maxInterruptions: Int,
    // GitHub나 DB, 라이브러리를 받는 곳에 이만큼 닿지 않으면 기다리지 않고 실패로 끝낸다.
    val outageLimit: Duration,
) {
    init {
        require(maxInterruptions > 0) { "ade.worker.max-interruptions는 0보다 커야 합니다." }
        require(!outageLimit.isNegative) { "ade.worker.outage-limit은 0보다 작을 수 없습니다." }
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
