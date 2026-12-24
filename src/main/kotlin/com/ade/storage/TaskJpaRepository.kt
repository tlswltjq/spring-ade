package com.ade.storage

import java.time.Instant
import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.jpa.repository.Modifying
import org.springframework.data.jpa.repository.Query

interface TaskJpaRepository : JpaRepository<TaskEntity, String> {
    // 진행 중인 작업은 유일 제약(uq_task_active) 때문에 많아야 하나다.
    fun findByRepoAndIssueNumberAndScopeAndStatusIn(
        repo: String,
        issueNumber: Int,
        scope: String,
        statuses: Collection<String>,
    ): TaskEntity?

    // 가장 오래 기다린 작업을 잠그고 읽는다. 다른 트랜잭션이 잠근 작업은 기다리지 않고 건너뛴다(skip locked).
    @Query(
        "select * from task where status = 'QUEUED' order by created_at, id limit 1 for update skip locked",
        nativeQuery = true,
    )
    fun lockNextQueued(): TaskEntity?

    fun findByStatusOrderByCreatedAt(status: String): List<TaskEntity>

    // DB의 상태가 from일 때만 바꾸고, 바꾼 행의 수를 돌려준다.
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query(
        "update TaskEntity t set t.status = :status, t.failureReason = :failureReason, t.prUrl = :prUrl, " +
            "t.updatedAt = :updatedAt where t.taskId = :id and t.status = :from",
    )
    fun updateStatus(id: String, from: String, status: String, failureReason: String?, prUrl: String?, updatedAt: Instant): Int

    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query(
        "update TaskEntity t set t.status = 'FAILED', t.failureReason = :failureReason, t.updatedAt = :updatedAt " +
            "where t.status = 'RUNNING'",
    )
    fun failRunning(failureReason: String, updatedAt: Instant): Int
}
