package com.ade.storage

import com.ade.domain.FixResult
import com.ade.domain.TaskFix
import com.ade.domain.TaskId
import jakarta.persistence.EntityManager
import java.time.Instant
import org.springframework.stereotype.Repository

// Data Access 레이어. CI 실패를 고치는 일의 저장소다. table task_fix를 읽고 쓴다. 쓰는 것은 부르는 쪽이 연 트랜잭션 안에서 한다.
@Repository
class TaskFixRepository(
    private val taskFixJpaRepository: TaskFixJpaRepository,
    private val entityManager: EntityManager,
) {
    fun append(fix: TaskFix) {
        entityManager.persist(
            TaskFixEntity(
                id = TaskFixId(fix.taskId.value, fix.number),
                headCommit = fix.headCommit,
                failedJobs = fix.failedJobs.take(TaskFixEntity.MAX_FAILED_JOBS_LENGTH),
                failureLog = fix.failureLog,
                createdAt = fix.createdAt,
                result = fix.result?.name,
                finishedAt = fix.finishedAt,
            ),
        )
        entityManager.flush()
    }

    // 그 작업의 고치기. 번호 순서다.
    fun findAll(id: TaskId): List<TaskFix> = taskFixJpaRepository.findByIdTaskIdOrderByIdFixNumber(id.value).map { it.toDomain() }

    fun finish(id: TaskId, number: Int, result: FixResult, finishedAt: Instant) {
        val entity: TaskFixEntity = taskFixJpaRepository.findById(TaskFixId(id.value, number)).orElseThrow()
        entity.result = result.name
        entity.finishedAt = finishedAt
        entityManager.flush()
    }

    private fun TaskFixEntity.toDomain() =
        TaskFix(TaskId(id.taskId), id.fixNumber, headCommit, failedJobs, failureLog, createdAt, result?.let { FixResult.valueOf(it) }, finishedAt)
}
