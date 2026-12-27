package com.ade.storage

import java.math.BigDecimal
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

    // 비용을 모르는 모델과 시도는 들지 않는다.
    @Query(
        """
        select coalesce(sum(u.estimated_cost_usd), 0)
          from task t join task_attempt a on a.task_id = t.id join task_attempt_usage u on u.attempt_id = a.id
         where t.id = :taskId and a.attempt_number > t.budget_after_attempt
        """,
        nativeQuery = true,
    )
    fun sumCosts(taskId: String): BigDecimal

    // 값이 빠진 모델이 있으면 끝까지 센 것이 아니다.
    @Query(
        """
        select coalesce(sum(case when a.status <> 'RUNNING' and a.usage_complete and used.missing = 0 then coalesce(used.known, 0)
                                 else greatest(coalesce(used.known, 0), coalesce(a.limit_usd, 0)) end), 0)
          from task t join task_attempt a on a.task_id = t.id
               join lateral (select sum(u.estimated_cost_usd) as known, count(*) - count(u.estimated_cost_usd) as missing from task_attempt_usage u where u.attempt_id = a.id) used
         where t.goal_id = :goalId
        """,
        nativeQuery = true,
    )
    fun sumGoalCosts(goalId: String): BigDecimal

    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query(
        "update TaskAttemptEntity a set a.status = :status, a.failureReason = :failureReason, a.finishedAt = :finishedAt, a.chargedUsd = a.reservedUsd " +
            "where a.status = 'RUNNING'",
    )
    fun updateRunning(status: String, failureReason: String, finishedAt: Instant): Int
}
