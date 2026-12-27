package com.ade.storage

import com.ade.domain.ProjectId
import com.ade.domain.SubmissionAction
import com.ade.domain.SubmissionKey
import com.ade.domain.SubmittedRequest
import java.time.Instant
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Repository

// Data Access 레이어. 접수한 요청의 key를 적는다. table submission_key를 읽고 쓴다.
@Repository
class SubmissionKeyRepository(
    private val jdbcClient: JdbcClient,
) {
    fun find(projectId: ProjectId, action: SubmissionAction, key: SubmissionKey): SubmittedRequest? =
        jdbcClient.sql("select payload_hash, result_id from submission_key where project_id = ? and action = ? and request_key = ?").params(projectId.value, action.name, key.value)
            .query { row, _ -> SubmittedRequest(row.getString("payload_hash"), row.getString("result_id")) }.optional().orElse(null)

    // 이미 있는 key면 그대로 두고 false다. 다른 트랜잭션이 같은 key를 적는 중이면 끝나기를 기다린다.
    fun append(projectId: ProjectId, action: SubmissionAction, key: SubmissionKey, payloadHash: String, resultId: String, createdAt: Instant): Boolean = jdbcClient.sql(
        """
        insert into submission_key (project_id, action, request_key, payload_hash, result_id, created_at) values (?, ?, ?, ?, ?, ?)
        on duplicate key update created_at = submission_key.created_at
        """,
    ).params(projectId.value, action.name, key.value, payloadHash, resultId, createdAt.toDateTime()).update() == 1
}
