package com.ade.storage

import java.time.Instant
import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.jpa.repository.Modifying
import org.springframework.data.jpa.repository.Query

interface TaskAttemptJpaRepository : JpaRepository<TaskAttemptEntity, String> {
    fun findByTaskIdOrderByAttemptNumber(taskId: String): List<TaskAttemptEntity>

    @Query(
        "select a.taskId from TaskAttemptEntity a, TaskEntity t where t.taskId = a.taskId and t.status = 'QUEUED' and a.status = 'SUCCEEDED' " +
            "and a.rejected = false and a.attemptNumber = (select max(b.attemptNumber) from TaskAttemptEntity b where b.taskId = a.taskId)",
    )
    fun findResumableTaskIds(): List<String>

    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query(
        "update TaskAttemptEntity a set a.status = :status, a.failureReason = :failureReason, a.finishedAt = :finishedAt, a.chargedUsd = a.reservedUsd " +
            "where a.status = 'RUNNING'",
    )
    fun updateRunning(status: String, failureReason: String, finishedAt: Instant): Int
}
