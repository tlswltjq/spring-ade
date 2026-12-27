package com.ade.storage

import com.ade.domain.ActiveTaskExistsException
import com.ade.domain.AdeMode
import com.ade.domain.FailureCause
import com.ade.domain.GoalId
import com.ade.domain.NoChange
import com.ade.domain.NoChangeResult
import com.ade.domain.ProjectId
import com.ade.domain.RepositoryRef
import com.ade.domain.RevisionId
import com.ade.domain.Task
import com.ade.domain.TaskId
import com.ade.domain.TaskKind
import com.ade.domain.TaskStatus
import jakarta.persistence.EntityManager
import java.time.Instant
import org.hibernate.exception.ConstraintViolationException
import org.hibernate.exception.LockAcquisitionException
import org.springframework.data.repository.findByIdOrNull
import org.springframework.stereotype.Repository
import org.springframework.transaction.support.TransactionTemplate

// Data Access 레이어. 작업의 저장소다. table task를 읽고 쓴다.
// domain 값(Task)을 받고 돌려준다. Entity와 JPA repository는 이 패키지 밖에서 쓰지 않는다.
@Repository
class TaskRepository(
    private val taskJpaRepository: TaskJpaRepository,
    private val entityManager: EntityManager,
    private val transactionTemplate: TransactionTemplate,
    private val mode: AdeMode,
) {
    // 새 작업을 저장한다. 같은 저장소, 이슈, 범위에 진행 중인 작업이 있으면 ActiveTaskExistsException이다.
    fun append(task: Task) {
        val entity = TaskEntity(
            taskId = task.id.value,
            kind = task.kind.name,
            repo = task.repo,
            issueNumber = task.issueNumber,
            scope = task.scope ?: WHOLE_ISSUE,
            instruction = task.instruction,
            agentName = task.agentName,
            afterTaskId = task.after?.value,
            baseBranch = task.baseBranch,
            status = task.status.name,
            cancelState = "AVAILABLE",
            failureReason = task.failureReason,
            failureCause = task.failureCause?.name,
            noChangeResult = task.noChange?.result?.name,
            noChangeNote = task.noChange?.note,
            noChangeReason = task.noChange?.reason,
            noChangeEvidence = task.noChange?.evidence?.joinToString("\n"),
            noChangeAcceptedBy = task.noChange?.acceptedBy,
            noChangeAcceptedAt = task.noChange?.acceptedAt,
            prUrl = task.prUrl,
            createdAt = task.createdAt,
            updatedAt = task.updatedAt,
            fixNumber = task.fixNumber,
            projectId = task.projectId?.value,
            revisionId = task.revisionId?.value,
            goalId = task.goalId?.value,
        )
        rejectingDeadlock { insert(entity) }
    }

    private fun insert(entity: TaskEntity) {
        rejectingOverlap {
            // 저장 하나가 트랜잭션이다. 유일 제약 위반을 여기서 알아채려고 그 안에서 바로 DB에 보낸다(flush).
            // 새 행이라 persist로 넣는다. save는 id가 있는 Entity를 기존 행으로 보고 먼저 조회한다(merge).
            transactionTemplate.executeWithoutResult {
                entityManager.persist(entity)
                entityManager.flush()
            }
        }
    }

    fun find(id: TaskId): Task? = taskJpaRepository.findByIdOrNull(id.value)?.toDomain()

    // 순서는 정해져 있지 않다.
    fun findAll(ids: List<TaskId>): List<Task> = taskJpaRepository.findAllById(ids.map { it.value }).map { it.toDomain() }

    // 그 이슈에 맡긴 작업 모두. 오래된 것부터다.
    fun findAll(repository: RepositoryRef, issueNumber: Int): List<Task> =
        taskJpaRepository.findByRepoKeyAndIssueNumberOrderByCreatedAt(repository.key, issueNumber).map { it.toDomain() }

    // 그 번호의 PR을 연 작업.
    fun findByPullRequest(repository: RepositoryRef, number: Int): Task? = taskJpaRepository.findByPullRequest(repository.key, number)?.toDomain()

    // 그 작업들을 먼저 끝나야 할 작업으로 둔 작업. 상태를 가리지 않는다.
    fun findWaitingFor(ids: List<TaskId>): List<Task> = taskJpaRepository.findByAfterTaskIdInOrderByCreatedAt(ids.map { it.value }).map { it.toDomain() }

    // 그 작업들이 prior를 기다리게 한다. 부르는 쪽이 연 트랜잭션 안에서 부른다.
    fun changePrior(ids: List<TaskId>, prior: TaskId) {
        taskJpaRepository.changePrior(ids.map { it.value }, prior.value)
    }

    // 그 저장소, 이슈, 범위의 진행 중인 작업. 없으면 null이다.
    fun findActive(repository: RepositoryRef, issueNumber: Int, scope: String?): Task? =
        taskJpaRepository.findByRepoKeyAndIssueNumberAndScopeAndStatusIn(repository.key, issueNumber, scope ?: WHOLE_ISSUE, ACTIVE_STATUSES)
            ?.toDomain()

    // 그 작업이 QUEUED면 잠그고 읽는다. 아니거나 다른 트랜잭션이 잠갔으면 null이다. 부르는 쪽이 연 트랜잭션이 끝날 때까지 잠근다.
    fun lockQueued(id: TaskId): Task? = taskJpaRepository.lockQueued(id.value)?.toDomain()

    // 다른 트랜잭션이 끝나기를 기다려 그 작업을 잠그고, 지금의 값을 읽는다.
    fun lock(id: TaskId): Task? = taskJpaRepository.lock(id.value)?.toDomain()

    // 그 상태인 작업. 오래된 것부터다.
    fun find(status: TaskStatus): List<Task> = taskJpaRepository.findByStatusOrderByCreatedAt(status.name).map { it.toDomain() }

    // 그 프로젝트의 실행 중인 작업.
    fun findRunning(projectId: ProjectId): List<Task> =
        taskJpaRepository.findByStatusAndProjectIdOrderByCreatedAt(TaskStatus.RUNNING.name, projectId.value).map { it.toDomain() }

    // 기다리는 작업 가운데 먼저 끝나야 할 작업이 끝났고, 프로젝트가 일을 맡는 것. 오래된 것부터다.
    fun findReady(): List<Task> = taskJpaRepository.findReady(mode == AdeMode.LOCAL).map { it.toDomain() }

    // 기다리는 작업인데 먼저 끝나야 할 작업이 아직 끝나지 않았는지.
    fun isBlocked(id: TaskId): Boolean = taskJpaRepository.countBlocked(id.value) > 0

    // PR이 병합되거나 닫힌 때. PR이 없으면 상태가 마지막으로 바뀐 때다. PR이 열려 있을 때도 그렇다.
    fun findEndedAt(id: TaskId): Instant? = taskJpaRepository.findEndedAt(id.value)

    // 상태와 그에 딸린 값을 저장한다. DB의 상태가 from이 아니거나 취소를 받았으면 바꾸지 않고 false다.
    // 끝난 작업을 다시 진행 중으로 바꾸려는데 그사이 같은 범위의 작업이 생겼으면 ActiveTaskExistsException이다.
    fun update(task: Task, from: TaskStatus): Boolean = if (from.isEnded) rejectingDeadlock { updateStatus(task, from) } else updateStatus(task, from)

    private fun updateStatus(task: Task, from: TaskStatus): Boolean = rejectingOverlap {
        taskJpaRepository.updateStatus(
            id = task.id.value,
            from = from.name,
            status = task.status.name,
            failureReason = task.failureReason?.take(TaskEntity.MAX_FAILURE_REASON_LENGTH),
            failureCause = task.failureCause?.name,
            prUrl = task.prUrl,
            noChangeResult = task.noChange?.result?.name,
            noChangeNote = task.noChange?.note,
            noChangeReason = task.noChange?.reason,
            noChangeEvidence = task.noChange?.evidence?.joinToString("\n"),
            fixNumber = task.fixNumber,
            updatedAt = task.updatedAt,
        ) == 1
    }

    // 바꿀 것이 없다고 끝났지만 확인되지 않은 작업을 사람이 끝난 것으로 한다. 그런 작업이 아니면 그대로 둔다.
    fun acceptNoChange(id: TaskId, by: String?, at: Instant) {
        taskJpaRepository.acceptNoChange(id.value, by, at)
    }

    // 지금까지의 시도가 쓴 금액을 작업의 상한에서 세지 않게 한다. 부르는 쪽이 연 트랜잭션 안에서 부른다.
    fun restartBudget(id: TaskId) {
        taskJpaRepository.restartBudget(id.value)
    }

    // Goal이 나눈 이슈를 맡은 작업인데 Goal이 적혀 있지 않으면 적는다. 부르는 쪽이 연 트랜잭션 안에서, 작업을 잠근 뒤에 부른다.
    fun joinGoal(id: TaskId, goalId: GoalId) {
        taskJpaRepository.joinGoal(id.value, goalId.value)
    }

    // 끝난 Goal의 작업을 사람이 다시 맡겼다. 이제부터 따로 맡긴 작업과 같다. 부르는 쪽이 연 트랜잭션 안에서 부른다.
    fun leaveGoal(id: TaskId) {
        taskJpaRepository.leaveGoal(id.value)
    }

    // 따를 설정이 없는(옮겨 온) 작업이 이제부터 이 설정을 따르게 한다. 이미 있으면 그대로 둔다. 부르는 쪽이 연 트랜잭션 안에서 부른다.
    fun pinRevision(id: TaskId, revisionId: RevisionId) {
        taskJpaRepository.pinRevision(id.value, revisionId.value)
    }

    // RUNNING인 작업의 취소를 받는다. RUNNING이 아니거나 이미 취소를 막았으면 false다.
    fun requestCancel(id: TaskId, updatedAt: Instant): Boolean = taskJpaRepository.requestCancel(id.value, updatedAt) == 1

    // RUNNING인 작업의 취소를 이제부터 받지 않는다. 이미 받았으면 false다.
    fun closeCancel(id: TaskId): Boolean = taskJpaRepository.closeCancel(id.value) == 1

    // 취소를 받은 작업을 CANCELED로 끝낸다. 받지 않았으면 false다.
    fun finishCancel(id: TaskId, updatedAt: Instant): Boolean = taskJpaRepository.finishCancel(id.value, updatedAt) == 1

    // 진행 중인 작업과 겹쳤다는 유일 제약 위반만 바꾸고 나머지는 그대로 던진다.
    private fun <T> rejectingOverlap(write: () -> T): T = try {
        write()
    } catch (e: RuntimeException) {
        val violated: String = generateSequence<Throwable>(e) { it.cause }
            .filterIsInstance<ConstraintViolationException>().firstOrNull()?.constraintName.orEmpty()
        throw if (violated.contains(TaskEntity.UNIQUE_ACTIVE_CONSTRAINT)) ActiveTaskExistsException() else e
    }

    // 진행 중인 작업을 새로 만들 때, 같은 범위의 작업이 끝나거나 되돌려지는 순간과 겹치면 유일 제약을 확인하다가 deadlock이 날 수 있다. 겹친 것과 같이 다룬다.
    private fun <T> rejectingDeadlock(write: () -> T): T = try {
        write()
    } catch (e: RuntimeException) {
        throw if (generateSequence<Throwable>(e) { it.cause }.any { it is LockAcquisitionException }) ActiveTaskExistsException() else e
    }

    private fun TaskEntity.toDomain(): Task = Task(
        id = TaskId(taskId),
        repo = repo,
        issueNumber = issueNumber,
        scope = scope.takeIf { it != WHOLE_ISSUE },
        instruction = instruction,
        agentName = agentName,
        after = afterTaskId?.let { TaskId(it) },
        baseBranch = baseBranch,
        status = TaskStatus.valueOf(status),
        cancelRequested = cancelState == "REQUESTED",
        failureReason = failureReason,
        prUrl = prUrl,
        createdAt = createdAt,
        updatedAt = updatedAt,
        fixNumber = fixNumber,
        cancelClosed = cancelState == "CLOSED",
        projectId = projectId?.let { ProjectId(it) },
        revisionId = revisionId?.let { RevisionId(it) },
        kind = TaskKind.valueOf(kind),
        goalId = goalId?.let { GoalId(it) },
        failureCause = failureCause?.let { FailureCause.valueOf(it) },
        noChange = noChangeResult?.let {
            NoChange(NoChangeResult.valueOf(it), noChangeNote.orEmpty(), noChangeReason, noChangeEvidence?.lines()?.filter { line -> line.isNotEmpty() }.orEmpty(), noChangeAcceptedBy, noChangeAcceptedAt)
        },
    )

    companion object {
        // 범위가 없는 작업(이슈 전체)의 scope column 값.
        private const val WHOLE_ISSUE = ""

        // V37__add_inquiry.sql의 column active가 1이 되는 상태와 같아야 한다.
        private val ACTIVE_STATUSES: List<String> =
            listOf(TaskStatus.QUEUED, TaskStatus.RUNNING, TaskStatus.ASKED, TaskStatus.PUSHED).map { it.name }
    }
}
