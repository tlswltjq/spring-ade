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

// 가장 오래 기다린 작업을 하나 꺼내 RUNNING으로 바꾸고 실행 시도를 만든다. 기다리는 작업이 없으면 null이다.
@Component
@ConditionalOnWorker
class TaskClaimer(
    private val taskRepository: TaskRepository,
    private val taskAttemptRepository: TaskAttemptRepository,
    private val taskMover: TaskMover,
    private val agentProfile: AgentProfile,
    private val clock: Clock,
) {
    // 상태를 바꾸는 것과 시도를 만드는 것이 한 트랜잭션이다. 시도 없이 RUNNING인 작업은 생기지 않는다.
    // READ COMMITTED로 연다. 기본값(REPEATABLE READ)은 읽은 행의 사이까지 잠가, 그동안 새 작업의 접수가 기다린다.
    @Transactional(isolation = Isolation.READ_COMMITTED)
    fun claim(): ClaimedTask? {
        val queued: Task = taskRepository.lockNextQueued() ?: return null
        val task: Task = taskMover.move(queued, TaskStatus.RUNNING)
        val attempt = TaskAttempt(
            id = AttemptId("att_" + UUID.randomUUID().toString().replace("-", "")),
            taskId = task.id,
            number = taskAttemptRepository.lastNumber(task.id) + 1,
            agent = agentProfile,
            startedAt = Instant.now(clock),
        )
        taskAttemptRepository.append(attempt)
        return ClaimedTask(task, attempt)
    }
}
