package com.ade.storage

import com.ade.domain.IssueFlowMode
import com.ade.domain.IssueFlowPolicy
import com.ade.domain.ProjectId
import java.time.Instant
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Repository

// Data Access 레이어. 프로젝트의 이슈를 어디까지 자동으로 처리할지 저장한다. table project_issue_flow를 읽고 쓴다.
@Repository
class IssueFlowRepository(
    private val jdbcClient: JdbcClient,
) {
    // 저장한 적이 없으면 사용하지 않는 것이다.
    fun findPolicy(id: ProjectId): IssueFlowPolicy =
        jdbcClient.sql("select mode, since from project_issue_flow where project_id = ?").param(id.value)
            .query { row, _ -> IssueFlowPolicy(IssueFlowMode.valueOf(row.getString("mode")), row.instant("since")) }.optional().orElse(IssueFlowPolicy.OFF)

    fun savePolicy(id: ProjectId, policy: IssueFlowPolicy, now: Instant) {
        jdbcClient.sql(
            """
            insert into project_issue_flow (project_id, mode, since, updated_at) values (?, ?, ?, ?) as new
            on duplicate key update mode = new.mode, since = new.since, updated_at = new.updated_at
            """,
        ).params(listOf(id.value, policy.mode.name, policy.since?.toDateTime(), now.toDateTime())).update()
    }

    // 모든 프로젝트에서 끈다.
    fun turnOffAll(now: Instant) {
        jdbcClient.sql("update project_issue_flow set mode = 'OFF', since = null, updated_at = ? where mode <> 'OFF'").param(now.toDateTime()).update()
    }
}
