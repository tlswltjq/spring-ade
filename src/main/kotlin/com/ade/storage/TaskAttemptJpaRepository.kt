package com.ade.storage

import java.time.Instant
import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.jpa.repository.Modifying
import org.springframework.data.jpa.repository.Query

interface TaskAttemptJpaRepository : JpaRepository<TaskAttemptEntity, String> {
    @Query("select coalesce(max(a.attemptNumber), 0) from TaskAttemptEntity a where a.taskId = :taskId")
    fun findLastNumber(taskId: String): Int

    fun findByTaskIdOrderByAttemptNumber(taskId: String): List<TaskAttemptEntity>

    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query(
        "update TaskAttemptEntity a set a.status = :status, a.failureReason = :failureReason, a.finishedAt = :finishedAt " +
            "where a.status = 'RUNNING'",
    )
    fun updateRunning(status: String, failureReason: String, finishedAt: Instant): Int
}
