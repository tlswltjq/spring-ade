package com.ade.storage

import java.time.Instant
import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.jpa.repository.Modifying
import org.springframework.data.jpa.repository.Query

interface TaskAttemptJpaRepository : JpaRepository<TaskAttemptEntity, String> {
    fun findByTaskIdOrderByAttemptNumber(taskId: String): List<TaskAttemptEntity>

    // 기다리는 작업부터 읽는다(straight_join). 순서를 MySQL에 맡기면 쌓인 시도를 모두 훑을 때가 있다.
    @Query(
        """
        select straight_join a.task_id from task t join task_attempt a on a.task_id = t.id
         where t.status = 'QUEUED' and a.status = 'SUCCEEDED' and a.rejected = false and a.fix_number = t.fix_number
           and a.attempt_number = (select max(b.attempt_number) from task_attempt b where b.task_id = t.id)
        """,
        nativeQuery = true,
    )
    fun findResumableTaskIds(): List<String>

    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query(
        "update TaskAttemptEntity a set a.status = :status, a.failureReason = :failureReason, a.finishedAt = :finishedAt, a.chargedUsd = a.reservedUsd " +
            "where a.status = 'RUNNING'",
    )
    fun updateRunning(status: String, failureReason: String, finishedAt: Instant): Int
}
