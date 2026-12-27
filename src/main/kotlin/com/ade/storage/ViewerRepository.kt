package com.ade.storage

import com.ade.domain.GitHubUser
import com.ade.domain.UserId
import com.ade.domain.Viewer
import com.ade.domain.WorkspaceId
import java.time.Instant
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Repository

// Data Access 레이어. 로그인한 사람과 그 사람의 workspace. table ade_user, workspace, workspace_member를 읽고 쓴다. token은 저장하지 않는다.
@Repository
class ViewerRepository(
    private val jdbcClient: JdbcClient,
) {
    // 이미 있는 사람이면 이름만 바꾼다. 그 행은 부르는 쪽의 트랜잭션이 끝날 때까지 잠긴다.
    fun saveUser(newId: UserId, user: GitHubUser, now: Instant) {
        jdbcClient.sql("insert into ade_user (id, github_user_id, login, created_at) values (?, ?, ?, ?) on duplicate key update login = ?")
            .params(newId.value, user.id, user.login, now.toDateTime(), user.login).update()
    }

    // 저장한 사람에게 workspace를 만들어 준다.
    fun appendWorkspace(id: WorkspaceId, user: GitHubUser, now: Instant) {
        jdbcClient.sql("insert into workspace (id, name, created_at) values (?, ?, ?)").params(id.value, user.login, now.toDateTime()).update()
        jdbcClient.sql("insert into workspace_member (workspace_id, user_id, role) select ?, id, 'OWNER' from ade_user where github_user_id = ?").params(id.value, user.id).update()
    }

    // workspace가 아직 없으면 null이다.
    fun find(gitHubUserId: Long): Viewer? = jdbcClient.sql(
        "select u.id, m.workspace_id, u.github_user_id, u.login from ade_user u join workspace_member m on m.user_id = u.id where u.github_user_id = ?",
    ).param(gitHubUserId).query { row, _ -> Viewer(UserId(row.getString("id")), WorkspaceId(row.getString("workspace_id")), row.getLong("github_user_id"), row.getString("login")) }
        .optional().orElse(null)
}
