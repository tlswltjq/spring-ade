package com.ade.storage

import com.ade.domain.AgentResult
import com.ade.domain.AttemptId
import com.ade.domain.AttemptStatus
import com.ade.domain.TaskAttempt
import com.ade.domain.TaskId
import jakarta.persistence.EntityManager
import java.time.Instant
import org.springframework.stereotype.Repository

// Data Access 레이어. 실행 시도의 저장소다. table task_attempt를 읽고 쓴다.
// 쓰는 메서드는 부르는 쪽이 연 트랜잭션 안에서 부른다.
@Repository
class TaskAttemptRepository(
    private val taskAttemptJpaRepository: TaskAttemptJpaRepository,
    private val entityManager: EntityManager,
) {
    fun append(attempt: TaskAttempt) {
        entityManager.persist(
            TaskAttemptEntity(
                attemptId = attempt.id.value,
                taskId = attempt.taskId.value,
                attemptNumber = attempt.number,
                status = AttemptStatus.RUNNING.name,
                agentName = attempt.agent.name,
                executor = attempt.agent.executor.name,
                model = attempt.agent.model,
                resourceName = attempt.agent.resourceName,
                billing = attempt.agent.billing.name,
                image = null,
                cliVersion = null,
                sessionId = null,
                startedAt = attempt.startedAt,
                finishedAt = null,
                failureReason = null,
                finalResponse = null,
            ),
        )
        entityManager.flush()
    }

    // 그 작업의 마지막 시도 번호. 시도가 없으면 0이다.
    fun lastNumber(taskId: TaskId): Int = taskAttemptJpaRepository.findLastNumber(taskId.value)

    // 실행 결과를 저장한다.
    fun finish(id: AttemptId, result: AgentResult, finishedAt: Instant) {
        val entity: TaskAttemptEntity = taskAttemptJpaRepository.findById(id.value).orElseThrow()
        check(entity.status == AttemptStatus.RUNNING.name) { "이미 끝난 시도입니다: ${id.value}" }
        entity.status = result.outcome.attemptStatus.name
        entity.image = result.image
        entity.cliVersion = result.cliVersion
        entity.sessionId = result.sessionId
        entity.failureReason = result.failureReason?.take(TaskEntity.MAX_FAILURE_REASON_LENGTH)
        entity.finalResponse = result.finalResponse
        entity.finishedAt = finishedAt
        entityManager.flush()
    }

    // RUNNING인 시도를 모두 끝내고 그 수를 돌려준다.
    fun finishRunning(status: AttemptStatus, failureReason: String, finishedAt: Instant): Int =
        taskAttemptJpaRepository.updateRunning(status.name, failureReason, finishedAt)
}
