package com.ade.domain

import com.ade.ConditionalOnWorker
import com.ade.storage.TaskAttemptRepository
import com.ade.storage.TaskRepository
import java.time.Clock
import java.time.Instant
import java.util.UUID
import org.springframework.stereotype.Component
import org.springframework.transaction.annotation.Isolation
import org.springframework.transaction.annotation.Transactional

// 가장 오래 기다린 작업을 하나 꺼내 RUNNING으로 바꾸고, 자원을 예약해 실행 시도를 만든다. 기다리는 작업이나 쓸 수 있는 자원, 맡을 에이전트가 없으면 null이다.
// 지난번에 agent가 끝난 뒤 서버가 멈췄거나 push하지 못한 작업이면 새 시도를 만들지 않고 그 시도를 이어 간다.
@Component
@ConditionalOnWorker
class TaskClaimer(
    private val taskRepository: TaskRepository,
    private val taskAttemptRepository: TaskAttemptRepository,
    private val taskMover: TaskMover,
    private val workspaceManager: WorkspaceManager,
    private val cancelSignals: CancelSignals,
    private val agentReader: AgentReader,
    private val agentResources: AgentResources,
    private val resourceReserver: ResourceReserver,
    private val clock: Clock,
) {
    // 상태를 바꾸는 것과 시도를 만드는 것이 한 트랜잭션이다. 시도 없이 RUNNING인 작업은 생기지 않는다.
    // READ COMMITTED로 연다. 기본값(REPEATABLE READ)은 읽은 행의 사이까지 잠가, 그동안 새 작업의 접수가 기다린다.
    @Transactional(isolation = Isolation.READ_COMMITTED)
    fun claim(): ClaimedTask? {
        val queued: Task = taskRepository.lockNextQueued() ?: return null
        val last: AttemptRecord? = taskAttemptRepository.findAll(queued.id).lastOrNull()
        if (last?.status == AttemptStatus.SUCCEEDED && !last.rejected && workspaceManager.exists(queued)) {
            // agent는 다시 실행하지 않으므로 에이전트를 고르거나 자원을 예약하지 않는다.
            val finished = TaskAttempt(last.id, queued.id, last.number, last.startedAt)
            val task: Task = taskMover.move(queued, TaskStatus.RUNNING)
            return ClaimedTask(task, finished, assignment = null, cancelSignals.open(task.id))
        }
        // 접수할 때 등록된 에이전트만 받으므로, 없는 것은 에이전트를 고를 수 없던 때에 접수한 작업뿐이다. 기본 에이전트를 등록할 때까지 기다린다.
        val agent: RegisteredAgent = agentReader.findFor(queued) ?: return null
        // 에이전트를 등록한 뒤에 자원의 설정이 바뀌었을 수 있다.
        val resource: AgentResource = try {
            agentResources.candidates(agent.profile).first()
        } catch (e: AgentRejectedException) {
            return fail(queued, "에이전트 ${agent.profile.name}이 쓰는 자원의 설정이 바뀌어 실행할 수 없습니다. 자원의 설정(ade.resources)을 확인해 주세요.")
        }
        // 자원이 없으면 작업은 QUEUED로 남아 다음 회차에 다시 본다.
        val reservation: Reservation = resourceReserver.reserve(resource, agent.profile) ?: return null
        val task: Task = taskMover.move(queued, TaskStatus.RUNNING)
        val cancel: CancelSignal = cancelSignals.open(task.id)
        val attempt = TaskAttempt(
            id = AttemptId("att_" + UUID.randomUUID().toString().replace("-", "")),
            taskId = task.id,
            number = (last?.number ?: 0) + 1,
            startedAt = Instant.now(clock),
        )
        val assignment = AgentAssignment(agent, reservation)
        taskAttemptRepository.append(attempt, assignment)
        return ClaimedTask(task, attempt, assignment, cancel)
    }

    // 기다려도 실행할 수 없는 작업이다. 설정이나 에이전트를 고친 뒤 다시 맡기면 된다.
    private fun fail(task: Task, reason: String): ClaimedTask? {
        taskMover.move(task, TaskStatus.FAILED, failureReason = reason)
        return null
    }
}
