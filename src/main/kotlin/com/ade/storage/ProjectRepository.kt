package com.ade.storage

import com.ade.domain.AgentRuntime
import com.ade.domain.Check
import com.ade.domain.GitHubRepository
import com.ade.domain.Project
import com.ade.domain.ProjectId
import com.ade.domain.ProjectRevision
import com.ade.domain.ProjectSettings
import com.ade.domain.ProjectStanding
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

    // 그 프로젝트를 함께 쓰는 사람의 GitHub 이름. 마지막으로 로그인했을 때의 것이다.
    fun findMembers(id: ProjectId): List<String> = jdbcClient.sql(
        "select u.login from project p join workspace_member m on m.workspace_id = p.workspace_id join ade_user u on u.id = m.user_id where p.id = ? order by u.created_at, u.id",
    ).param(id.value).query(String::class.java).list().filterNotNull()

    fun findAll(): List<Project> = jdbcClient.sql("$SELECT order by p.created_at, p.id").query { row, _ -> toProject(row) }.list()

    fun findAll(workspaceId: WorkspaceId): List<Project> =
        jdbcClient.sql("$SELECT where p.workspace_id = ? order by p.created_at, p.id").param(workspaceId.value).query { row, _ -> toProject(row) }.list()

    // 읽으면서, 부르는 쪽의 트랜잭션이 끝날 때까지 다른 곳에서 바꾸지 못하게 한다.
    fun lock(id: ProjectId): Project? {
        jdbcClient.sql("select id from project where id = ? for update").param(id.value).query(String::class.java).optional()
        return jdbcClient.sql("$SELECT where p.id = ? for share of p").param(id.value).query { row, _ -> toProject(row) }.optional().orElse(null)
    }

    // 지금 일을 맡는 것.
    fun findReady(): List<Project> = jdbcClient.sql("$SELECT where p.id in (${ProjectSql.READY_IDS}) order by p.created_at, p.id").query { row, _ -> toProject(row) }.list()

    // 지금의 상태와 저장소를 볼 수 있는지.
    fun findStanding(id: ProjectId): ProjectStanding? = standing(id, lock = "")

    // 읽으면서, 부르는 쪽의 트랜잭션이 끝날 때까지 상태를 바꾸지 못하게 한다. 다른 곳에서도 이것으로 함께 읽을 수 있다.
    fun lockStanding(id: ProjectId): ProjectStanding? = standing(id, lock = "for share of p")

    // 부르는 쪽의 트랜잭션이 끝날 때까지 이 프로젝트에 새 작업을 접수하는 것을 하나로 줄 세운다.
    // project의 행을 혼자 잠그면, 작업을 잠근 채 답(reply)을 적으려고 그 행을 함께 읽는 worker와 서로를 기다리게 된다. 접수하는 쪽만 잠그는 저장소의 행을 쓴다.
    fun lockSubmissions(id: ProjectId) {
        jdbcClient.sql("select r.id from project p join github_repository r on r.id = p.repository_id where p.id = ? for update of r").param(id.value).query(Long::class.java).optional()
    }

    private fun standing(id: ProjectId, lock: String): ProjectStanding? = jdbcClient.sql(
        """
        select p.state, r.has_access and i.status = 'ACTIVE' as reachable
          from project p join github_repository r on r.id = p.repository_id join github_installation i on i.id = r.installation_id
         where p.id = ? $lock
        """,
    ).param(id.value).query { row, _ -> ProjectStanding(ProjectState.valueOf(row.getString("state")), row.getBoolean("reachable")) }.optional().orElse(null)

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

    fun setActiveRevision(id: ProjectId, revisionId: RevisionId?) {
        jdbcClient.sql("update project set active_revision_id = ? where id = ?").params(listOf(revisionId?.value, id.value)).update()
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

    // 활성화했거나 마지막으로 저장한 설정과, 끝나지 않은 작업, 분석, 검증이 따르는 설정의 실행 환경.
    fun findRuntimesInUse(): List<AgentRuntime> = jdbcClient.sql(
        """
        select v.image, v.setup, v.allowed_hosts from project_revision v
         where v.id in (select active_revision_id from project where active_revision_id is not null)
            or v.revision = (select max(last.revision) from project_revision last where last.project_id = v.project_id)
            or v.id in (select revision_id from task where active = 1 and revision_id is not null)
            or v.id in (select revision_id from analysis where active = 1 and revision_id is not null)
            or v.id in (select revision_id from project_verification where active = 1)
        """,
    ).query { row, _ -> toRuntime(row) }.list()

    // 진행 중인 작업과 분석, 끝나지 않은 Goal의 수.
    fun countActive(id: ProjectId): Int = jdbcClient.sql(
        "select (select count(*) from task where project_id = :id and active = 1) + (select count(*) from analysis where project_id = :id and active = 1) " +
            "+ (select count(*) from goal where project_id = :id and ended_at is null)",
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
        runtime = toRuntime(row),
        createdBy = row.getString("created_by")?.let { UserId(it) },
        createdAt = checkNotNull(row.instant("created_at")),
    )

    private fun toRuntime(row: ResultSet) =
        AgentRuntime(row.getString("image"), row.getString("setup"), row.getString("allowed_hosts")?.let { json.readValue(it, Array<String>::class.java).toSet() })

    private class CheckJson(val paths: List<String>, val command: String, val timeLimitSeconds: Long, val dependsOn: List<String>)

    companion object {
        private const val SELECT =
            "select p.*, r.installation_id, r.full_name, r.default_branch, r.is_private from project p join github_repository r on r.id = p.repository_id"
    }
}
