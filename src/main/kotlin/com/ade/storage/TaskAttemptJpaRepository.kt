package com.ade.storage

import java.time.Instant
import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.jpa.repository.Modifying
import org.springframework.data.jpa.repository.Query

interface TaskAttemptJpaRepository : JpaRepository<TaskAttemptEntity, String> {
    fun findByTaskIdOrderByAttemptNumber(taskId: String): List<TaskAttemptEntity>

    fun findByStatus(status: String): List<TaskAttemptEntity>

    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query(
        "update TaskAttemptEntity a set a.status = 'INTERRUPTED', a.failureReason = :failureReason, a.finishedAt = :finishedAt, a.chargedUsd = a.reservedUsd " +
            "where a.attemptId = :id and a.status = 'RUNNING'",
    )
    fun interrupt(id: String, failureReason: String, finishedAt: Instant): Int

    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query(
        "update TaskAttemptEntity a set a.status = :status, a.failureReason = :failureReason, a.finishedAt = :finishedAt, a.chargedUsd = a.reservedUsd " +
            "where a.status = 'RUNNING'",
    )
    fun updateRunning(status: String, failureReason: String, finishedAt: Instant): Int
}
