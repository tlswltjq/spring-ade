package com.ade.storage

import java.time.Instant
import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.jpa.repository.Modifying
import org.springframework.data.jpa.repository.Query

interface TaskJpaRepository : JpaRepository<TaskEntity, String> {
    // 진행 중인 작업은 유일 제약(uq_task_active) 때문에 많아야 하나다.
    fun findByRepoKeyAndIssueNumberAndScopeAndStatusIn(
        repoKey: String,
        issueNumber: Int,
        scope: String,
        statuses: Collection<String>,
    ): TaskEntity?

    fun findByRepoKeyAndIssueNumberOrderByCreatedAt(repoKey: String, issueNumber: Int): List<TaskEntity>

    @Query("select t from TaskEntity t join PullRequestEntity p on p.taskId = t.taskId where t.repoKey = :repoKey and p.prNumber = :number")
    fun findByPullRequest(repoKey: String, number: Int): TaskEntity?

    @Query("select t.* from task t where t.id in (select link.task_id from task_prior link where link.prior_id in (:ids)) order by t.created_at", nativeQuery = true)
    fun findWaitingFor(ids: Collection<String>): List<TaskEntity>

    // 다른 트랜잭션이 잠근 작업은 기다리지 않고 건너뛴다(skip locked).
    @Query("select * from task where id = :id and status = 'QUEUED' for update skip locked", nativeQuery = true)
    fun lockQueued(id: String): TaskEntity?

    @Query("select * from task where id = :id for update", nativeQuery = true)
    fun lock(id: String): TaskEntity?

    fun findByStatusOrderByCreatedAt(status: String): List<TaskEntity>

    fun findByStatusAndProjectIdOrderByCreatedAt(status: String, projectId: String): List<TaskEntity>

    @Query("select t.* from ${TaskSql.WAITING} and ${TaskSql.READY} order by t.created_at", nativeQuery = true)
    fun findReady(local: Boolean): List<TaskEntity>

    @Query("select count(*) from ${TaskSql.WAITING} and not ${TaskSql.PRIOR_ENDED} and t.id = :id", nativeQuery = true)
    fun countBlocked(id: String): Int

    @Query("select coalesce(p.endedAt, t.noChangeAcceptedAt, t.updatedAt) from TaskEntity t left join PullRequestEntity p on p.taskId = t.taskId where t.taskId in :ids")
    fun findEndedAt(ids: Collection<String>): List<Instant>

    // DB의 상태가 from이고 취소를 받지 않았을 때만 바꾸고, 바꾼 행의 수를 돌려준다.
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query(
        "update TaskEntity t set t.status = :status, t.cancelState = 'AVAILABLE', t.failureReason = :failureReason, t.failureCause = :failureCause, t.prUrl = :prUrl, " +
            "t.noChangeResult = :noChangeResult, t.noChangeNote = :noChangeNote, t.noChangeReason = :noChangeReason, t.noChangeEvidence = :noChangeEvidence, " +
            "t.fixNumber = :fixNumber, t.updatedAt = :updatedAt where t.taskId = :id and t.status = :from and t.cancelState <> 'REQUESTED'",
    )
    fun updateStatus(
        id: String, from: String, status: String, failureReason: String?, failureCause: String?, prUrl: String?,
        noChangeResult: String?, noChangeNote: String?, noChangeReason: String?, noChangeEvidence: String?, fixNumber: Int, updatedAt: Instant,
    ): Int

    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query(
        "update task set no_change_result = 'ACCEPTED', no_change_accepted_by = :by, no_change_accepted_at = :at where id = :id and status = 'NO_CHANGES' and no_change_result in ${TaskSql.UNDECIDED}",
        nativeQuery = true,
    )
    fun acceptNoChange(id: String, by: String?, at: Instant): Int

    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query(
        "update task set budget_after_attempt = (select coalesce(max(a.attempt_number), 0) from task_attempt a where a.task_id = :id) where id = :id",
        nativeQuery = true,
    )
    fun restartBudget(id: String): Int

    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("update TaskEntity t set t.goalId = :goalId where t.taskId = :id and t.goalId is null")
    fun joinGoal(id: String, goalId: String): Int

    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("update TaskEntity t set t.goalId = null where t.taskId = :id")
    fun leaveGoal(id: String): Int

    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("update TaskEntity t set t.revisionId = :revisionId where t.taskId = :id and t.revisionId is null")
    fun pinRevision(id: String, revisionId: String): Int

    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("update TaskEntity t set t.baseBranch = :baseBranch, t.revisionId = :revisionId where t.taskId = :id")
    fun changeBase(id: String, baseBranch: String, revisionId: String?): Int

    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("update TaskEntity t set t.cancelState = 'REQUESTED', t.updatedAt = :updatedAt where t.taskId = :id and t.status = 'RUNNING' and t.cancelState <> 'CLOSED'")
    fun requestCancel(id: String, updatedAt: Instant): Int

    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("update TaskEntity t set t.cancelState = 'CLOSED' where t.taskId = :id and t.status = 'RUNNING' and t.cancelState = 'AVAILABLE'")
    fun closeCancel(id: String): Int

    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query(
        "update TaskEntity t set t.status = 'CANCELED', t.cancelState = 'AVAILABLE', t.updatedAt = :updatedAt " +
            "where t.taskId = :id and t.status = 'RUNNING' and t.cancelState = 'REQUESTED'",
    )
    fun finishCancel(id: String, updatedAt: Instant): Int
}
