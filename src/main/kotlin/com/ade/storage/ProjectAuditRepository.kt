package com.ade.storage

import com.ade.domain.BlockAudit
import com.ade.domain.ProjectId
import com.ade.domain.RecheckId
import com.ade.domain.UserId
import java.time.Instant
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Repository

// Data Access 레이어. 누가 무엇을 바꿨는지 적는다. table project_audit에 더하고 읽기만 한다.
@Repository
class ProjectAuditRepository(
    private val jdbcClient: JdbcClient,
) {
    // userId가 없으면 서버가 한 것이다. detail에 token을 넣지 않는다.
    fun append(action: String, detail: String, at: Instant, userId: UserId? = null, projectId: ProjectId? = null) {
        jdbcClient.sql("insert into project_audit (user_id, project_id, action, detail, created_at) values (?, ?, ?, ?, ?)")
            .params(listOf(userId?.value, projectId?.value, action, detail.take(MAX_DETAIL), at.toDateTime())).update()
    }

    // 지금까지 적은 마지막 기록의 번호. 하나도 없으면 0이다.
    fun findLastId(): Long = jdbcClient.sql("select coalesce(max(id), 0) from project_audit").query(Long::class.java).single()

    // 권한을 다시 확인하는 동안 그 설치의 프로젝트를 막거나 푼 것. 다시 확인한 프로젝트(own)는 그사이 다른 설치로 옮겨 갔어도 든다. 프로젝트마다 마지막 것 하나다.
    fun findLastBlocks(id: RecheckId, own: ProjectId): List<BlockAudit> = jdbcClient.sql(
        """
        select a.project_id, a.action, a.detail from project_audit a
         where a.id in (
            select max(moved.id) from project_audit moved join project p on p.id = moved.project_id join github_repository r on r.id = p.repository_id
             where moved.id > ? and moved.id <= ? and moved.action in ('BLOCK', 'UNBLOCK') and (r.installation_id = ? or p.id = ?)
             group by moved.project_id)
        """,
    ).params(id.afterAudit, id.lastAudit, id.installationId, own.value).query { row, _ -> BlockAudit(ProjectId(row.getString("project_id")), row.getString("action") == "BLOCK", row.getString("detail")) }.list()

    companion object {
        private const val MAX_DETAIL = 500
    }
}
