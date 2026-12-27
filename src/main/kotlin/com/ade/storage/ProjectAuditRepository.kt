package com.ade.storage

import com.ade.domain.ProjectId
import com.ade.domain.UserId
import java.time.Instant
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Repository

// Data Access 레이어. 누가 무엇을 바꿨는지 적는다. table project_audit에 더하기만 한다.
@Repository
class ProjectAuditRepository(
    private val jdbcClient: JdbcClient,
) {
    // userId가 없으면 서버가 한 것이다. detail에 token을 넣지 않는다.
    fun append(action: String, detail: String, at: Instant, userId: UserId? = null, projectId: ProjectId? = null) {
        jdbcClient.sql("insert into project_audit (user_id, project_id, action, detail, created_at) values (?, ?, ?, ?, ?)")
            .params(listOf(userId?.value, projectId?.value, action, detail.take(MAX_DETAIL), at.toDateTime())).update()
    }

    companion object {
        private const val MAX_DETAIL = 500
    }
}
