package com.ade.storage

import com.ade.domain.AnalysisStatus
import com.ade.domain.IssueWatch
import com.ade.domain.MigrationMapping
import com.ade.domain.MigrationResult
import com.ade.domain.OldRecords
import com.ade.domain.ProjectId
import com.ade.domain.RevisionId
import com.ade.domain.TaskStatus
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Repository

// Data Access 레이어. 프로젝트가 없는 옛 기록을 세고 프로젝트로 옮긴다. 쓰는 것은 부르는 쪽이 연 트랜잭션 안에서 한다.
@Repository
class MigrationRepository(
    private val jdbcClient: JdbcClient,
) {
    // 옮기지 않은 기록이 있는 저장소의 이름.
    fun findNames(): List<String> = jdbcClient.sql(
        """
        select repo from task where project_id is null union select repo from analysis where project_id is null
         union select repo from reply where project_id is null union select repo from issue_watch where project_id is null
         order by repo
        """,
    ).query(String::class.java).list().filterNotNull()

    fun readRecords(name: String): OldRecords = OldRecords(
        name = name,
        tasks = countByStatus("task", name).mapKeys { TaskStatus.valueOf(it.key) },
        analyses = countByStatus("analysis", name).mapKeys { AnalysisStatus.valueOf(it.key) },
        openPullRequests = count("select count(*) from pull_request p join task t on t.id = p.task_id where p.state = 'OPEN' and t.project_id is null and t.repo = :name", name),
        watched = findWatch(name) != null,
    )

    private fun countByStatus(table: String, name: String): Map<String, Int> =
        jdbcClient.sql("select status, count(*) as size from $table where project_id is null and repo = ? group by status").param(name)
            .query { row, _ -> row.getString("status") to row.getInt("size") }.list().toMap()

    // 끝나지 않은 옛 작업과 분석을, 부르는 쪽의 트랜잭션이 끝날 때까지 바꾸지 못하게 한다.
    fun lockActive(names: List<String>) {
        if (names.isEmpty()) return
        listOf("task", "analysis").forEach {
            jdbcClient.sql("select id from $it where project_id is null and active = 1 and repo in (:names) order by id for update").param("names", names).query(String::class.java).list()
        }
    }

    // 그 이름들의 기록을 프로젝트로 옮기면, 진행 중인 일은 하나라는 제약(uq_task_active, uq_analysis_active)에 걸리는지.
    fun hasOverlap(projectId: ProjectId, names: List<String>): Boolean = listOf("task" to "issue_number, scope", "analysis" to "issue_number").any { (table, key) ->
        jdbcClient.sql(
            "select count(*) from (select 1 from $table where active = 1 and (project_id = :id or (project_id is null and repo in (:names))) group by $key having count(*) > 1) overlapping",
        ).param("id", projectId.value).param("names", names).query(Int::class.java).single() > 0
    }

    fun hasOtherBaseBranch(name: String, baseBranch: String): Boolean =
        jdbcClient.sql("select count(*) from task where project_id is null and active = 1 and repo = ? and base_branch <> ?").params(name, baseBranch).query(Int::class.java).single() > 0

    // 아직 옮기지 않은 것만이다.
    fun findWatch(name: String): IssueWatch? = jdbcClient.sql("select started_at, read_until from issue_watch where project_id is null and repo = ?").param(name)
        .query { row, _ -> IssueWatch(checkNotNull(row.instant("started_at")), checkNotNull(row.instant("read_until"))) }.optional().orElse(null)

    fun hasMovedWatch(projectId: ProjectId): Boolean =
        jdbcClient.sql("select count(*) from issue_watch where project_id = ?").param(projectId.value).query(Int::class.java).single() > 0

    // 멈추거나 막히거나 보관한 적이 있는지.
    fun wasStopped(projectId: ProjectId): Boolean =
        jdbcClient.sql("select count(*) from project_audit where project_id = ? and action in ('PAUSE', 'BLOCK', 'ARCHIVE')").param(projectId.value).query(Int::class.java).single() > 0

    fun moveWatch(projectId: ProjectId, watch: IssueWatch) {
        jdbcClient.sql("update project set watch_from = ?, read_until = ? where id = ?").params(watch.startedAt.toDateTime(), watch.readUntil.toDateTime(), projectId.value).update()
    }

    fun markWatchMoved(name: String, projectId: ProjectId) {
        jdbcClient.sql("update issue_watch set project_id = ? where project_id is null and repo = ?").params(projectId.value, name).update()
    }

    // updated_at은 바꾸지 않는다. 얼마나 기다렸는지를 거기서 센다.
    fun move(mapping: MigrationMapping, revisionId: RevisionId): MigrationResult {
        val tasks: Int = update(
            """
            update task set project_id = :id, revision_id = if(active = 1 or id in (select task_id from pull_request where state = 'OPEN'), :revision, null)
             where project_id is null and repo = :name
            """,
            mapping, revisionId,
        )
        val analyses: Int = update("update analysis set project_id = :id, revision_id = if(active = 1, :revision, null) where project_id is null and repo = :name", mapping, revisionId)
        update("update reply set project_id = :id where project_id is null and repo = :name", mapping, revisionId)
        update("update inquiry set project_id = :id where project_id is null and repo = :name", mapping, revisionId)
        // 맡지 못한 댓글에는 작업이 없어 주소로 찾는다.
        update(
            """
            update issue_request set project_id = :id
             where project_id is null and (locate(concat('/', :name, '/issues/'), comment_url) > 0
                or task_id in (select id from task where project_id = :id) or analysis_id in (select id from analysis where project_id = :id))
            """,
            mapping, revisionId,
        )
        return MigrationResult(mapping.oldName, mapping.projectId, tasks, analyses)
    }

    private fun update(sql: String, mapping: MigrationMapping, revisionId: RevisionId): Int =
        jdbcClient.sql(sql).param("id", mapping.projectId.value).param("revision", revisionId.value).param("name", mapping.oldName).update()

    private fun count(sql: String, name: String): Int = jdbcClient.sql(sql).param("name", name).query(Int::class.java).single()
}
