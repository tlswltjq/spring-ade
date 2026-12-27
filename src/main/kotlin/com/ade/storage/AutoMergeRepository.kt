package com.ade.storage

import com.ade.domain.AutoMergePolicy
import com.ade.domain.AutoMergeState
import com.ade.domain.AutoMergeStatus
import com.ade.domain.MergeMethod
import com.ade.domain.ProjectId
import com.ade.domain.TaskId
import java.sql.ResultSet
import java.time.Instant
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Repository

// Data Access 레이어. 자동 병합의 규칙과 PR마다의 진행의 저장소다. table project_auto_merge와 auto_merge를 읽고 쓴다.
@Repository
class AutoMergeRepository(
    private val jdbcClient: JdbcClient,
) {
    // 저장한 적이 없으면 꺼져 있는 기본값이다.
    fun findPolicy(id: ProjectId): AutoMergePolicy =
        jdbcClient.sql("select * from project_auto_merge where project_id = ?").param(id.value).query { row, _ -> toPolicy(row) }.optional().orElse(AutoMergePolicy.DEFAULT)

    fun savePolicy(id: ProjectId, policy: AutoMergePolicy, now: Instant) {
        jdbcClient.sql(
            """
            insert into project_auto_merge (project_id, enabled, reviewer, merge_method, max_files, max_lines, protected_paths, version, updated_at)
            values (?, ?, ?, ?, ?, ?, ?, ?, ?) as new
            on duplicate key update enabled = new.enabled, reviewer = new.reviewer, merge_method = new.merge_method, max_files = new.max_files, max_lines = new.max_lines,
                protected_paths = new.protected_paths, version = new.version, updated_at = new.updated_at
            """,
        ).params(
            listOf(id.value, policy.enabled, policy.reviewer, policy.method.name, policy.maxFiles, policy.maxLines, policy.protectedPaths.joinToString("\n"), policy.version, now.toDateTime()),
        ).update()
    }

    // 모든 프로젝트에서 끈다. 끈 수를 돌려준다.
    fun turnOffAll(now: Instant): Int =
        jdbcClient.sql("update project_auto_merge set enabled = false, version = version + 1, updated_at = ? where enabled").param(now.toDateTime()).update()

    fun find(id: TaskId): AutoMergeState? = jdbcClient.sql("select * from auto_merge where task_id = ?").param(id.value).query { row, _ -> toState(row) }.optional().orElse(null)

    fun findAll(ids: List<TaskId>): List<AutoMergeState> =
        if (ids.isEmpty()) emptyList() else jdbcClient.sql("select * from auto_merge where task_id in (:ids)").param("ids", ids.map { it.value }).query { row, _ -> toState(row) }.list()

    fun save(state: AutoMergeState) {
        jdbcClient.sql(
            """
            insert into auto_merge (task_id, status, head_commit, head_since, reason, notified, policy_version, merge_commit, updated_at)
            values (?, ?, ?, ?, ?, ?, ?, ?, ?) as new
            on duplicate key update status = new.status, head_commit = new.head_commit, head_since = new.head_since, reason = new.reason, notified = new.notified,
                policy_version = new.policy_version, merge_commit = new.merge_commit, updated_at = new.updated_at
            """,
        ).params(
            with(state) { listOf(taskId.value, status.name, headCommit, headSince.toDateTime(), reason, notified, policyVersion, mergeCommit, updatedAt.toDateTime()) },
        ).update()
    }

    // 그 프로젝트에서 지금 병합하려는 다른 PR이 있는지. CI가 실패했거나 작업이 멈췄으면 사람을 기다릴 수 있어 세지 않는다.
    fun hasOtherActive(id: ProjectId, except: TaskId): Boolean = jdbcClient.sql(
        """
        select count(*) from auto_merge a join task t on t.id = a.task_id join pull_request p on p.task_id = a.task_id
         where t.project_id = ? and a.task_id <> ? and a.status in ('ACTIVE', 'MERGING') and p.state = 'OPEN'
           and (p.ci_status is null or p.ci_status in ('RUNNING', 'PASSED')) and t.status in ('PR_OPENED', 'QUEUED', 'RUNNING')
        """,
    ).params(id.value, except.value).query(Int::class.java).single() > 0

    private fun toPolicy(row: ResultSet) = AutoMergePolicy(
        enabled = row.getBoolean("enabled"),
        reviewer = row.getString("reviewer"),
        method = MergeMethod.valueOf(row.getString("merge_method")),
        maxFiles = row.getInt("max_files"),
        maxLines = row.getInt("max_lines"),
        protectedPaths = row.getString("protected_paths").lines().filter { it.isNotEmpty() },
        version = row.getInt("version"),
    )

    private fun toState(row: ResultSet) = AutoMergeState(
        taskId = TaskId(row.getString("task_id")),
        status = AutoMergeStatus.valueOf(row.getString("status")),
        headCommit = row.getString("head_commit"),
        headSince = checkNotNull(row.instant("head_since")),
        reason = row.getString("reason"),
        notified = row.getString("notified"),
        policyVersion = row.getInt("policy_version"),
        mergeCommit = row.getString("merge_commit"),
        updatedAt = checkNotNull(row.instant("updated_at")),
    )
}
