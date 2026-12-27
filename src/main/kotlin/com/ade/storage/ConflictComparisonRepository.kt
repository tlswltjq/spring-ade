package com.ade.storage

import com.ade.domain.AdeMode
import com.ade.domain.ComparedChanges
import com.ade.domain.ComparedCommits
import com.ade.domain.ConflictComparison
import com.ade.domain.TaskId
import java.time.Instant
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Repository
import tools.jackson.databind.ObjectMapper
import tools.jackson.module.kotlin.readValue

// Data Access 레이어. 충돌한 PR을 견준 것(table conflict_comparison). 작업마다 마지막 것 하나다.
@Repository
class ConflictComparisonRepository(
    private val jdbcClient: JdbcClient,
    private val objectMapper: ObjectMapper,
    private val mode: AdeMode,
) {
    // 충돌한 채 열려 있는 PR의 작업. 본 지 오래된 것부터고, 일을 맡지 않는 프로젝트의 것은 뺀다(PullRequestRepository.findToTrack과 같다).
    fun findConflicted(): List<TaskId> = jdbcClient.sql(
        """
        select p.task_id from pull_request p join task t on t.id = p.task_id left join conflict_comparison c on c.task_id = p.task_id
         where p.state = 'OPEN' and p.conflicted and (:local or t.project_id in (${ProjectSql.READY_IDS})) order by c.checked_at, p.task_id
        """,
    ).param("local", mode == AdeMode.LOCAL).query(String::class.java).list().filterNotNull().map { TaskId(it) }

    fun find(id: TaskId): ConflictComparison? = jdbcClient.sql("select * from conflict_comparison where task_id = ?").param(id.value).query { row, _ ->
        ConflictComparison(
            id,
            row.getString("base_commit")?.let { ComparedCommits(it, row.getString("head_commit")) },
            row.getString("changes")?.let { objectMapper.readValue<ComparedChanges>(it) },
            row.getString("failure"),
            row.getInt("failures"),
            checkNotNull(row.instant("compared_at")),
            checkNotNull(row.instant("checked_at")),
        )
    }.optional().orElse(null)

    // 지금의 PR commit을 견준 결과가 있는지.
    fun isCompared(id: TaskId): Boolean = jdbcClient.sql(
        "select count(*) from conflict_comparison c join pull_request p on p.task_id = c.task_id and p.head_commit = c.head_commit where c.task_id = ? and c.changes is not null",
    ).param(id.value).query(Int::class.java).single() > 0

    fun save(comparison: ConflictComparison) = with(comparison) {
        jdbcClient.sql(
            """
            insert into conflict_comparison (task_id, base_commit, head_commit, changes, failure, failures, compared_at, checked_at) values (:id, :base, :head, :changes, :failure, :failures, :comparedAt, :checkedAt)
            on duplicate key update base_commit = :base, head_commit = :head, changes = :changes, failure = :failure, failures = :failures, compared_at = :comparedAt, checked_at = :checkedAt
            """,
        ).param("id", taskId.value).param("base", commits?.base).param("head", commits?.head).param("changes", changes?.let { objectMapper.writeValueAsString(it) })
            .param("failure", failure).param("failures", failures).param("comparedAt", comparedAt.toDateTime()).param("checkedAt", checkedAt.toDateTime()).update()
        Unit
    }

    fun markChecked(id: TaskId, checkedAt: Instant) {
        jdbcClient.sql("update conflict_comparison set checked_at = ? where task_id = ?").param(checkedAt.toDateTime()).param(id.value).update()
    }
}
