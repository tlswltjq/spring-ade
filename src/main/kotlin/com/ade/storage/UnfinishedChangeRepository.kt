package com.ade.storage

import com.ade.domain.AttemptId
import com.ade.domain.ProjectId
import com.ade.domain.TaskId
import com.ade.domain.UnfinishedChange
import com.ade.domain.UnfinishedStatus
import java.sql.ResultSet
import java.time.Instant
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Repository

// Data Access 레이어. table unfinished_change와 unfinished_setting을 읽고 쓴다.
@Repository
class UnfinishedChangeRepository(
    private val jdbcClient: JdbcClient,
) {
    fun isKept(projectId: ProjectId): Boolean =
        jdbcClient.sql("select kept from unfinished_setting where project_id = ?").param(projectId.value).query(Boolean::class.java).optional().orElse(false)

    // 부르는 쪽의 트랜잭션이 끝날 때까지 같은 프로젝트의 저장을 하나로 줄 세운다. 켜져 있는지는 잠근 뒤의 값이다.
    fun lockKept(projectId: ProjectId): Boolean =
        jdbcClient.sql("select kept from unfinished_setting where project_id = ? for update").param(projectId.value).query(Boolean::class.java).optional().orElse(false)

    fun setKept(projectId: ProjectId, kept: Boolean) {
        jdbcClient.sql("insert into unfinished_setting (project_id, kept) values (?, ?) as new on duplicate key update kept = new.kept").params(projectId.value, kept).update()
    }

    // 지금 보관 중인 것의 크기. 만료된 것은 세지 않는다.
    fun findStoredBytes(projectId: ProjectId, now: Instant): Long = jdbcClient
        .sql("select size_bytes from unfinished_change where project_id = ? and status = 'STORED' and expires_at > ? for update")
        .params(projectId.value, now.toDateTime()).query(Long::class.java).list().filterNotNull().sum()

    fun insert(change: UnfinishedChange, content: ByteArray?) {
        jdbcClient.sql("insert into unfinished_change (attempt_id, task_id, project_id, status, reason, base_commit, size_bytes, content, created_at, expires_at) values (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)")
            .params(
                listOf(
                    change.attemptId.value, change.taskId.value, change.projectId.value, change.status.name, change.reason, change.baseCommit,
                    change.sizeBytes, content, change.createdAt.toDateTime(), change.expiresAt?.toDateTime(),
                ),
            ).update()
    }

    fun find(attemptId: AttemptId): UnfinishedChange? =
        jdbcClient.sql("$SELECT where attempt_id = ?").param(attemptId.value).query { row, _ -> toChange(row) }.optional().orElse(null)

    fun findAll(taskId: TaskId): List<UnfinishedChange> =
        jdbcClient.sql("$SELECT where task_id = ? order by created_at desc, attempt_id").param(taskId.value).query { row, _ -> toChange(row) }.list()

    fun findExpired(now: Instant): List<UnfinishedChange> =
        jdbcClient.sql("$SELECT where status = 'STORED' and expires_at <= ?").param(now.toDateTime()).query { row, _ -> toChange(row) }.list()

    fun findContent(attemptId: AttemptId): ByteArray? = jdbcClient.sql("select content from unfinished_change where attempt_id = ? and content is not null")
        .param(attemptId.value).query { row, _ -> row.getBytes("content") }.optional().orElse(null)

    // 내용을 지우고 상태를 바꾼다. 보관 중이 아니었으면 false다.
    fun discard(attemptId: AttemptId, status: UnfinishedStatus): Boolean =
        jdbcClient.sql("update unfinished_change set status = ?, content = null where attempt_id = ? and status = 'STORED'").params(status.name, attemptId.value).update() == 1

    private fun toChange(row: ResultSet) = UnfinishedChange(
        attemptId = AttemptId(row.getString("attempt_id")),
        taskId = TaskId(row.getString("task_id")),
        projectId = ProjectId(row.getString("project_id")),
        status = UnfinishedStatus.valueOf(row.getString("status")),
        reason = row.getString("reason"),
        baseCommit = row.getString("base_commit"),
        sizeBytes = row.getInt("size_bytes"),
        createdAt = checkNotNull(row.instant("created_at")),
        expiresAt = row.instant("expires_at"),
    )

    companion object {
        private const val SELECT = "select attempt_id, task_id, project_id, status, reason, base_commit, size_bytes, created_at, expires_at from unfinished_change"
    }
}
