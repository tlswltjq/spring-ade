package com.ade.storage

import com.ade.domain.AgentRuntime
import com.ade.domain.Check
import com.ade.domain.GitHubRepository
import com.ade.domain.Project
import com.ade.domain.ProjectId
import com.ade.domain.ProjectRevision
import com.ade.domain.ProjectSettings
import com.ade.domain.ProjectState
import com.ade.domain.RevisionId
import com.ade.domain.UserId
import com.ade.domain.WorkspaceId
import java.sql.ResultSet
import java.time.Duration
import java.time.Instant
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Repository
import tools.jackson.databind.json.JsonMapper

// Data Access 레이어. 프로젝트와 그 설정의 저장소다. table project와 project_revision을 읽고 쓴다.
@Repository
class ProjectRepository(
    private val jdbcClient: JdbcClient,
    private val json: JsonMapper,
) {
    fun find(id: ProjectId): Project? = jdbcClient.sql("$SELECT where p.id = ?").param(id.value).query { row, _ -> toProject(row) }.optional().orElse(null)

    fun findByRepository(gitHubRepositoryId: Long): Project? =
        jdbcClient.sql("$SELECT where p.repository_id = ?").param(gitHubRepositoryId).query { row, _ -> toProject(row) }.optional().orElse(null)

    fun findAll(): List<Project> = jdbcClient.sql("$SELECT order by p.created_at, p.id").query { row, _ -> toProject(row) }.list()

    fun findAll(workspaceId: WorkspaceId): List<Project> =
        jdbcClient.sql("$SELECT where p.workspace_id = ? order by p.created_at, p.id").param(workspaceId.value).query { row, _ -> toProject(row) }.list()

    // 읽으면서, 부르는 쪽의 트랜잭션이 끝날 때까지 다른 곳에서 바꾸지 못하게 한다.
    fun lock(id: ProjectId): Project? {
        jdbcClient.sql("select id from project where id = ? for update").param(id.value).query(String::class.java).optional()
        return jdbcClient.sql("$SELECT where p.id = ? for share of p").param(id.value).query { row, _ -> toProject(row) }.optional().orElse(null)
    }

    // 이미 등록한 저장소면 그대로 두고 false다.
    fun append(project: Project): Boolean = jdbcClient.sql(
        """
        insert into project (id, workspace_id, repository_id, state, active_revision_id, watch_from, read_until, version, blocked_reason, created_at)
        values (?, ?, ?, ?, null, null, null, ?, null, ?) on duplicate key update version = project.version
        """,
    ).params(project.id.value, project.workspaceId.value, project.repository.id, project.state.name, project.version, project.createdAt.toDateTime()).update() == 1

    // 상태를 바꾸고 version을 하나 올린다. 잠근 뒤에 부른다.
    fun move(id: ProjectId, state: ProjectState, blockedReason: String? = null) {
        jdbcClient.sql("update project set state = ?, blocked_reason = ?, version = version + 1 where id = ?").params(listOf(state.name, blockedReason, id.value)).update()
    }

    fun setActiveRevision(id: ProjectId, revisionId: RevisionId) {
        jdbcClient.sql("update project set active_revision_id = ? where id = ?").params(revisionId.value, id.value).update()
    }

    // 이때보다 먼저 쓴 댓글에는 움직이지 않는다.
    fun startWatch(id: ProjectId, from: Instant) {
        jdbcClient.sql("update project set watch_from = ?, read_until = ? where id = ?").params(from.toDateTime(), from.toDateTime(), id.value).update()
    }

    // 새 설정을 저장했다. 화면을 연 뒤에 바뀐 것을 알 수 있게 한다.
    fun touch(id: ProjectId) {
        jdbcClient.sql("update project set version = version + 1 where id = ?").param(id.value).update()
    }

    fun append(revision: ProjectRevision) {
        val settings: ProjectSettings = revision.settings
        val checks: List<CheckJson> = settings.checks.map { CheckJson(it.paths, it.command, it.timeLimit.toSeconds(), it.dependsOn) }
        jdbcClient.sql(
            """
            insert into project_revision (id, project_id, revision, base_branch, agent, analyst, setup_profile, image, setup, allowed_hosts, checks, created_by, created_at)
            values (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            """,
        ).params(
            listOf(
                revision.id.value, revision.projectId.value, revision.number, settings.baseBranch, settings.agent, settings.analyst, settings.setupProfile,
                revision.runtime.image, revision.runtime.setup, revision.runtime.allowedHosts?.let { json.writeValueAsString(it) }, json.writeValueAsString(checks),
                revision.createdBy?.value, revision.createdAt.toDateTime(),
            ),
        ).update()
    }

    fun findRevision(id: RevisionId): ProjectRevision? =
        jdbcClient.sql("select * from project_revision where id = ?").param(id.value).query { row, _ -> toRevision(row) }.optional().orElse(null)

    fun findRevisions(ids: Collection<RevisionId>): List<ProjectRevision> =
        if (ids.isEmpty()) emptyList()
        else jdbcClient.sql("select * from project_revision where id in (:ids)").param("ids", ids.map { it.value }).query { row, _ -> toRevision(row) }.list()

    // 마지막으로 저장한 설정. 활성화하지 않았을 수 있다.
    fun findLatestRevision(id: ProjectId): ProjectRevision? =
        jdbcClient.sql("select * from project_revision where project_id = ? order by revision desc limit 1").param(id.value).query { row, _ -> toRevision(row) }.optional().orElse(null)

    // 진행 중인 작업과 분석의 수.
    fun countActive(id: ProjectId): Int = jdbcClient.sql(
        "select (select count(*) from task where project_id = :id and active = 1) + (select count(*) from analysis where project_id = :id and active = 1)",
    ).param("id", id.value).query(Int::class.java).single()

    private fun toProject(row: ResultSet) = Project(
        id = ProjectId(row.getString("id")),
        workspaceId = WorkspaceId(row.getString("workspace_id")),
        repository = GitHubRepository(
            row.getLong("repository_id"), row.getLong("installation_id"), row.getString("full_name"), row.getString("default_branch"), row.getBoolean("is_private"),
        ),
        state = ProjectState.valueOf(row.getString("state")),
        activeRevisionId = row.getString("active_revision_id")?.let { RevisionId(it) },
        watchFrom = row.instant("watch_from"),
        version = row.getInt("version"),
        blockedReason = row.getString("blocked_reason"),
        createdAt = checkNotNull(row.instant("created_at")),
    )

    private fun toRevision(row: ResultSet) = ProjectRevision(
        id = RevisionId(row.getString("id")),
        projectId = ProjectId(row.getString("project_id")),
        number = row.getInt("revision"),
        settings = ProjectSettings(
            baseBranch = row.getString("base_branch"),
            agent = row.getString("agent"),
            analyst = row.getString("analyst"),
            setupProfile = row.getString("setup_profile"),
            checks = json.readValue(row.getString("checks"), Array<CheckJson>::class.java).map { Check(it.paths, it.command, Duration.ofSeconds(it.timeLimitSeconds), it.dependsOn) },
        ),
        runtime = AgentRuntime(
            row.getString("image"), row.getString("setup"), row.getString("allowed_hosts")?.let { json.readValue(it, Array<String>::class.java).toSet() },
        ),
        createdBy = row.getString("created_by")?.let { UserId(it) },
        createdAt = checkNotNull(row.instant("created_at")),
    )

    private class CheckJson(val paths: List<String>, val command: String, val timeLimitSeconds: Long, val dependsOn: List<String>)

    companion object {
        private const val SELECT =
            "select p.*, r.installation_id, r.full_name, r.default_branch, r.is_private from project p join github_repository r on r.id = p.repository_id"
    }
}
