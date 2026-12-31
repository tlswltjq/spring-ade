package com.ade.storage

import com.ade.domain.AgentAssignment
import com.ade.domain.AgentExecutor
import com.ade.domain.AgentProfile
import com.ade.domain.AgentResource
import com.ade.domain.AgentResult
import com.ade.domain.AgentUsage
import com.ade.domain.AttemptId
import com.ade.domain.AttemptRecord
import com.ade.domain.AttemptStatus
import com.ade.domain.BillingType
import com.ade.domain.CheckOutcome
import com.ade.domain.CheckRecord
import com.ade.domain.CheckSkip
import com.ade.domain.GoalId
import com.ade.domain.PassedCheck
import com.ade.domain.TaskAttempt
import com.ade.domain.TaskId
import com.ade.domain.Verification
import jakarta.persistence.EntityManager
import java.math.BigDecimal
import java.math.RoundingMode
import java.time.Instant
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Repository

// Data Access 레이어. 실행 시도의 저장소다. table task_attempt를 읽고 쓴다.
// 쓰는 메서드는 부르는 쪽이 연 트랜잭션 안에서 부른다.
@Repository
class TaskAttemptRepository(
    private val taskAttemptJpaRepository: TaskAttemptJpaRepository,
    private val entityManager: EntityManager,
) {
    private val log: Logger = LoggerFactory.getLogger(javaClass)

    fun append(attempt: TaskAttempt, assignment: AgentAssignment) {
        val agent: AgentProfile = assignment.agent.profile
        val resource: AgentResource = assignment.reservation.resource
        entityManager.persist(
            TaskAttemptEntity(
                attemptId = attempt.id.value,
                taskId = attempt.taskId.value,
                attemptNumber = attempt.number,
                status = AttemptStatus.RUNNING.name,
                agentName = agent.name,
                agentVersion = assignment.agent.version,
                executor = agent.executor.name,
                model = agent.model,
                resourceName = resource.name,
                resourceReason = assignment.reservation.reason?.take(1000),
                billing = resource.type.billing.name,
                image = null,
                cliVersion = null,
                sessionId = null,
                startedAt = attempt.startedAt,
                finishedAt = null,
                failureReason = null,
                finalResponse = null,
                usageComplete = null,
                reservedUsd = assignment.reservation.usd,
                limitUsd = agent.budgetUsd,
                fixNumber = attempt.fixNumber,
            ),
        )
        entityManager.flush()
    }

    // 그 작업의 시도. 번호 순서다.
    fun findAll(taskId: TaskId): List<AttemptRecord> =
        taskAttemptJpaRepository.findByTaskIdOrderByAttemptNumber(taskId.value).map { toRecord(it) }

    // 기다리는 작업 가운데 마지막 시도의 결과를 다시 쓸 수 있는 것(AttemptRecord.isReusableFor).
    fun findResumable(): Set<TaskId> = taskAttemptJpaRepository.findResumableTaskIds().map { TaskId(it) }.toSet()

    // 그 작업이 쓴 추정 비용. 사람이 마지막으로 다시 시킨 뒤의 것만 센다(TaskRepository.restartBudget).
    fun sumCosts(taskId: TaskId): BigDecimal = taskAttemptJpaRepository.sumCosts(taskId.value)

    // 그 Goal의 작업이 쓴 추정 비용. 다시 시켰는지와 상관없이 모든 시도를 센다.
    // 실행 중이거나 얼마를 썼는지 다 알지 못하면 쓸 수 있던 만큼 쓴 것으로 본다. 예산에서 빼는 것(Reservation.charge)과 같다.
    fun sumCosts(goalId: GoalId): BigDecimal = taskAttemptJpaRepository.sumGoalCosts(goalId.value)

    fun isEnded(id: AttemptId): Boolean = taskAttemptJpaRepository.findById(id.value).orElseThrow().status != AttemptStatus.RUNNING.name

    // 실행 결과와 예산에서 뺄 금액을 저장한다.
    fun finish(id: AttemptId, result: AgentResult, chargedUsd: BigDecimal?, finishedAt: Instant) {
        val entity: TaskAttemptEntity = taskAttemptJpaRepository.findById(id.value).orElseThrow()
        check(entity.status == AttemptStatus.RUNNING.name) { "이미 끝난 시도입니다: ${id.value}" }
        entity.status = result.outcome.attemptStatus.name
        entity.image = result.image?.take(300)
        entity.cliVersion = result.cliVersion?.take(50)
        entity.sessionId = result.sessionId
        entity.failureReason = result.failureReason?.take(TaskEntity.MAX_FAILURE_REASON_LENGTH)
        entity.finalResponse = result.finalResponse
        entity.reviewParts = result.reviewParts
        entity.finishedAt = finishedAt
        // token을 쓰지 않은 것이 확실하다.
        if (!result.agentStarted) entity.limitUsd = BigDecimal.ZERO
        entity.chargedUsd = chargedUsd?.setScale(6, RoundingMode.UP)
        result.usage?.let { usage ->
            usage.models.mapNotNullTo(entity.usages) { TaskAttemptUsage.from(it) }
            // 모델 이름이 너무 길어 빠진 것이 있으면 일부만 센 것이다.
            entity.usageComplete = usage.complete && entity.usages.size == usage.models.size
        }
        result.quotas.mapNotNullTo(entity.quotas) { TaskAttemptQuota.from(it, entity.resourceName, finishedAt) }
        if (entity.usages.size != (result.usage?.models?.size ?: 0) || entity.quotas.size != result.quotas.size) {
            log.warn("이름이 너무 긴 모델이나 한도를 빼고 저장한다: attempt={}", id.value)
        }
        entityManager.flush()
    }

    // 다시 검증했으면 앞의 것을 대신한다. 무엇을 실행할지도 정하지 못했으면 null이고, 앞의 것을 지운다.
    fun saveVerification(id: AttemptId, verification: Verification?) {
        val entity: TaskAttemptEntity = taskAttemptJpaRepository.findById(id.value).orElseThrow()
        entity.verifiedAt = verification?.verifiedAt
        entity.changedFiles = verification?.changedFiles
        entity.checkSkip = verification?.skip?.name
        entity.checks.clear()
        verification?.checks?.mapTo(entity.checks) { TaskAttemptCheck.of(it) }
        entityManager.flush()
    }

    fun savePushed(id: AttemptId, commit: String) {
        taskAttemptJpaRepository.findById(id.value).orElseThrow().pushedCommit = commit
        entityManager.flush()
    }

    // agent가 바꾼 파일이 없는 것을 보고 검증을 시작한다. 이어서 할 때 검증이 만든 파일을 agent가 고친 것으로 알지 않게 한다.
    fun markNoChanges(id: AttemptId) {
        taskAttemptJpaRepository.findById(id.value).orElseThrow().foundNoChanges = true
        entityManager.flush()
    }

    // 이 시도의 결과를 다시 쓰지 않게 표시하고 이유를 남긴다. 작업에 적은 이유는 다시 맡기면 지워진다.
    // checkFailure는 통과하지 못한 검증과 그 출력이다. 검증 때문이 아니면 없다.
    fun reject(id: AttemptId, reason: String, checkFailure: String? = null) {
        val entity: TaskAttemptEntity = taskAttemptJpaRepository.findById(id.value).orElseThrow()
        entity.rejected = true
        entity.failureReason = reason.take(TaskEntity.MAX_FAILURE_REASON_LENGTH)
        entity.checkFailure = checkFailure
        entityManager.flush()
    }

    // RUNNING인 시도를 모두 끝내고 그 수를 돌려준다. 쓴 양을 모르므로 예약한 금액을 모두 쓴 것으로 적는다.
    fun finishRunning(status: AttemptStatus, failureReason: String, finishedAt: Instant): Int =
        taskAttemptJpaRepository.updateRunning(status.name, failureReason, finishedAt)

    // 그 작업의 RUNNING인 시도를 끝낸다. 없으면 아무것도 하지 않는다. 금액은 위와 같다.
    fun finishRunning(taskId: TaskId, status: AttemptStatus, failureReason: String, finishedAt: Instant) {
        val running: TaskAttemptEntity = taskAttemptJpaRepository.findByTaskIdOrderByAttemptNumber(taskId.value)
            .firstOrNull { it.status == AttemptStatus.RUNNING.name } ?: return
        running.status = status.name
        running.failureReason = failureReason
        running.finishedAt = finishedAt
        running.chargedUsd = running.reservedUsd
        entityManager.flush()
    }

    private fun toRecord(entity: TaskAttemptEntity): AttemptRecord {
        val checks: List<CheckRecord> = entity.checks.map { it.toRecord() }
        val verification: Verification? = entity.verifiedAt?.let { at -> Verification(at, entity.changedFiles ?: 0, entity.checkSkip?.let { CheckSkip.valueOf(it) }, checks) }
        // 기록을 남기기 전의 시도에는 통과한 것만 있다.
        val passed: List<CheckRecord> = if (verification?.isPassed == false) emptyList() else checks.filter { it.outcome == CheckOutcome.PASSED }
        return toRecord(entity, passed.map { PassedCheck(it.directory, it.command) }, verification)
    }

    private fun toRecord(entity: TaskAttemptEntity, passed: List<PassedCheck>, verification: Verification?) = AttemptRecord(
        id = AttemptId(entity.attemptId),
        number = entity.attemptNumber,
        status = AttemptStatus.valueOf(entity.status),
        agentName = entity.agentName,
        agentVersion = entity.agentVersion,
        executor = AgentExecutor.valueOf(entity.executor),
        model = entity.model,
        resourceName = entity.resourceName,
        resourceReason = entity.resourceReason,
        billing = BillingType.valueOf(entity.billing),
        image = entity.image,
        cliVersion = entity.cliVersion,
        sessionId = entity.sessionId,
        startedAt = entity.startedAt,
        finishedAt = entity.finishedAt,
        failureReason = entity.failureReason,
        finalResponse = entity.finalResponse,
        reviewParts = entity.reviewParts,
        usage = entity.usageComplete?.let { complete -> AgentUsage(entity.usages.map { it.toUsage() }, complete) },
        quotas = entity.quotas.map { it.toQuota() },
        checks = passed,
        rejected = entity.rejected,
        foundNoChanges = entity.foundNoChanges,
        checkFailure = entity.checkFailure,
        fixNumber = entity.fixNumber,
        verification = verification,
        pushedCommit = entity.pushedCommit,
        isUnused = entity.limitUsd?.signum() == 0,
    )
}
