package com.ade.storage

import com.ade.domain.GitHubInstallation
import com.ade.domain.GitHubRepository
import com.ade.domain.InstallationStatus
import com.ade.domain.WorkspaceId
import java.sql.ResultSet
import java.time.Instant
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Repository
import tools.jackson.databind.json.JsonMapper

// Data Access 레이어. GitHub App의 설치와 그것이 볼 수 있는 저장소를 적어 둔 것이다. table github_installation과 github_repository를 읽고 쓴다.
@Repository
class InstallationRepository(
    private val jdbcClient: JdbcClient,
    private val json: JsonMapper,
) {
    // 새로 적거나 GitHub에서 읽은 것으로 바꾼다. 어느 workspace의 것인지는 바꾸지 않는다.
    fun save(installation: GitHubInstallation, syncedAt: Instant) {
        jdbcClient.sql(
            """
            insert into github_installation (id, account_id, account_login, status, permissions, synced_at) values (:id, :account, :login, :status, :permissions, :at)
            on duplicate key update account_id = :account, account_login = :login, status = :status, permissions = :permissions, synced_at = :at
            """,
        ).param("id", installation.id).param("account", installation.accountId).param("login", installation.accountLogin).param("status", installation.status.name)
            .param("permissions", json.writeValueAsString(installation.permissions)).param("at", syncedAt.toDateTime()).update()
    }

    // 아직 어느 workspace의 것도 아니거나 이미 그 workspace의 것이면 true다. 다른 workspace의 것은 옮기지 않는다.
    fun assign(id: Long, workspaceId: WorkspaceId): Boolean {
        jdbcClient.sql("update github_installation set workspace_id = ? where id = ? and workspace_id is null").params(workspaceId.value, id).update()
        return jdbcClient.sql("select workspace_id from github_installation where id = ?").param(id).query(String::class.java).optional().orElse(null) == workspaceId.value
    }

    fun markStatus(id: Long, status: InstallationStatus, syncedAt: Instant) {
        jdbcClient.sql("update github_installation set status = ?, synced_at = ? where id = ?").params(status.name, syncedAt.toDateTime(), id).update()
    }

    fun find(id: Long): GitHubInstallation? = jdbcClient.sql("select * from github_installation where id = ?").param(id).query { row, _ -> toInstallation(row) }.optional().orElse(null)

    fun findAll(): List<GitHubInstallation> = jdbcClient.sql("select * from github_installation order by id").query { row, _ -> toInstallation(row) }.list()

    fun findAll(workspaceId: WorkspaceId): List<GitHubInstallation> =
        jdbcClient.sql("select * from github_installation where workspace_id = ? order by account_login").param(workspaceId.value).query { row, _ -> toInstallation(row) }.list()

    // 저장소 하나를 새로 적거나 GitHub에서 읽은 것으로 바꾸고, 볼 수 있다고 적는다.
    fun save(repository: GitHubRepository, syncedAt: Instant) {
        jdbcClient.sql(
            """
            insert into github_repository (id, installation_id, full_name, default_branch, is_private, has_access, synced_at)
            values (:id, :installation, :name, :branch, :private, true, :at)
            on duplicate key update installation_id = :installation, full_name = :name, default_branch = :branch, is_private = :private, has_access = true, synced_at = :at
            """,
        ).param("id", repository.id).param("installation", repository.installationId).param("name", repository.name).param("branch", repository.defaultBranch)
            .param("private", repository.isPrivate).param("at", syncedAt.toDateTime()).update()
    }

    fun markInaccessible(repositoryId: Long, syncedAt: Instant) {
        jdbcClient.sql("update github_repository set has_access = false, synced_at = ? where id = ?").params(syncedAt.toDateTime(), repositoryId).update()
    }

    fun findRepository(id: Long): GitHubRepository? = jdbcClient.sql("select * from github_repository where id = ?").param(id).query { row, _ -> toRepository(row) }.optional().orElse(null)

    // 그 설치에서 볼 수 있다고 적어 둔 저장소.
    fun findRepositories(installationId: Long): List<GitHubRepository> =
        jdbcClient.sql("select * from github_repository where installation_id = ? and has_access order by full_name").param(installationId).query { row, _ -> toRepository(row) }.list()

    fun isAccessible(repositoryId: Long): Boolean = jdbcClient.sql(
        "select count(*) from github_repository r join github_installation i on i.id = r.installation_id where r.id = ? and r.has_access and i.status = 'ACTIVE'",
    ).param(repositoryId).query(Int::class.java).single() > 0

    // 그 workspace가 연결한 설치로 지금 볼 수 있는지.
    fun isAccessible(repositoryId: Long, workspaceId: WorkspaceId): Boolean = jdbcClient.sql(
        "select count(*) from github_repository r join github_installation i on i.id = r.installation_id where r.id = ? and r.has_access and i.status = 'ACTIVE' and i.workspace_id = ?",
    ).params(repositoryId, workspaceId.value).query(Int::class.java).single() > 0

    private fun toInstallation(row: ResultSet): GitHubInstallation {
        val permissions: Map<String, String> = json.readValue(row.getString("permissions"), Map::class.java).entries.associate { "${it.key}" to "${it.value}" }
        return GitHubInstallation(row.getLong("id"), row.getLong("account_id"), row.getString("account_login"), InstallationStatus.valueOf(row.getString("status")), permissions)
    }

    private fun toRepository(row: ResultSet) =
        GitHubRepository(row.getLong("id"), row.getLong("installation_id"), row.getString("full_name"), row.getString("default_branch"), row.getBoolean("is_private"))
}
