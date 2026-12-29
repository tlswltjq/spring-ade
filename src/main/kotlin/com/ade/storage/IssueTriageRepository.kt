package com.ade.storage

import com.ade.domain.IssueLabel
import com.ade.domain.IssueTriage
import com.ade.domain.MergeGrade
import com.ade.domain.ProjectId
import com.ade.domain.RepositoryRef
import com.ade.domain.TriageDecision
import com.ade.domain.TriageId
import com.ade.domain.TriageResult
import com.ade.domain.TriageStatus
import java.sql.ResultSet
import java.time.Instant
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Repository

// Data Access 레이어. 이슈마다의 분류를 저장한다. table issue_triage를 읽는다.
@Repository
class IssueTriageRepository(
    private val jdbcClient: JdbcClient,
) {
    // 최근에 등록한 이슈부터. GitHub는 이슈의 번호를 등록한 순서대로 매긴다.
    fun findRecent(projectId: ProjectId, limit: Int): List<IssueTriage> =
        jdbcClient.sql("select * from issue_triage where project_id = ? order by issue_number desc limit ?").params(projectId.value, limit).query { row, _ -> toTriage(row) }.list()

    // since부터 분류를 시작한 이슈의 수. 분류하는 중인 것과 실패한 것도 센다.
    fun countStartedSince(projectId: ProjectId, since: Instant): Int =
        jdbcClient.sql("select count(*) from issue_triage where project_id = ? and started_at >= ?").params(projectId.value, since.toDateTime()).query(Int::class.java).single()

    private fun toTriage(row: ResultSet): IssueTriage {
        val status: TriageStatus = TriageStatus.valueOf(row.getString("status"))
        return IssueTriage(
            id = TriageId(row.getString("id")),
            repository = RepositoryRef(row.getString("repo"), ProjectId(row.getString("project_id"))),
            issueNumber = row.getInt("issue_number"),
            author = row.getString("author"),
            isTrusted = row.getBoolean("trusted"),
            status = status,
            attempts = row.getInt("attempts"),
            nextAttemptAt = row.instant("next_attempt_at"),
            result = if (status == TriageStatus.DONE) toResult(row) else null,
            failureReason = row.getString("failure_reason"),
            labeledAt = row.instant("labeled_at"),
            createdAt = checkNotNull(row.instant("created_at")),
            startedAt = row.instant("started_at"),
            finishedAt = row.instant("finished_at"),
            model = row.getString("model"),
            estimatedCostUsd = row.getBigDecimal("estimated_cost_usd"),
        )
    }

    private fun toResult(row: ResultSet) = TriageResult(
        kind = IssueLabel.valueOf(row.getString("kind")),
        grade = MergeGrade.valueOf(row.getString("grade")),
        decision = TriageDecision.valueOf(row.getString("decision")),
        reason = row.getString("reason"),
        duplicateOf = row.getInt("duplicate_of").takeUnless { row.wasNull() },
    )
}
