package com.ade.storage

import com.ade.domain.AgentAssignment
import com.ade.domain.IssueLabel
import com.ade.domain.IssueTriage
import com.ade.domain.MergeGrade
import com.ade.domain.OpenIssue
import com.ade.domain.ProjectId
import com.ade.domain.RepositoryRef
import com.ade.domain.TriageDecision
import com.ade.domain.TriageId
import com.ade.domain.TriageResult
import com.ade.domain.TriageSpending
import com.ade.domain.TriageStatus
import java.sql.ResultSet
import java.time.Instant
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Repository

// Data Access 레이어. 이슈마다의 분류를 저장한다. table issue_triage를 읽고 쓴다.
@Repository
class IssueTriageRepository(
    private val jdbcClient: JdbcClient,
) {
    // 최근에 등록한 이슈부터. GitHub는 이슈의 번호를 등록한 순서대로 매긴다.
    fun findRecent(projectId: ProjectId, limit: Int): List<IssueTriage> =
        jdbcClient.sql("select * from issue_triage where project_id = ? order by issue_number desc limit ?").params(projectId.value, limit).query { row, _ -> toTriage(row) }.list()

    // since부터 분류를 시작한 이슈의 수. 분류하는 중인 것과 실패한 것도 센다. onlyOutside면 저장소에 권한이 없는 사람이 등록한 것만 센다.
    fun countStartedSince(projectId: ProjectId, since: Instant, onlyOutside: Boolean = false): Int =
        jdbcClient.sql("select count(*) from issue_triage where project_id = ? and started_at >= ?${if (onlyOutside) " and not trusted" else ""}").params(projectId.value, since.toDateTime()).query(Int::class.java).single()

    // 이미 접수한 이슈의 번호.
    fun findKnown(projectId: ProjectId, numbers: Collection<Int>): Set<Int> =
        if (numbers.isEmpty()) emptySet()
        else jdbcClient.sql("select issue_number from issue_triage where project_id = :project and issue_number in (:numbers)").param("project", projectId.value).param("numbers", numbers).query { row, _ -> row.getInt(1) }.set()

    // 분류를 마치고 라벨까지 붙였거나, 분류하지 않기로 했는지.
    fun isSettled(projectId: ProjectId, number: Int): Boolean =
        jdbcClient.sql("select exists (select 1 from issue_triage where project_id = ? and issue_number = ? and (labeled_at is not null or status = 'SKIPPED'))").params(projectId.value, number).query(Boolean::class.java).single()

    // 이미 접수했으면 그대로 둔다.
    fun appendIfAbsent(projectId: ProjectId, repository: String, issue: OpenIssue, trusted: Boolean, now: Instant) {
        jdbcClient.sql(
            """
            insert into issue_triage (id, project_id, repo, issue_number, author, trusted, status, attempts, created_at) values (?, ?, ?, ?, ?, ?, 'WAITING', 0, ?)
            on duplicate key update id = issue_triage.id
            """,
        ).params(TriageId.next().value, projectId.value, repository, issue.number, issue.author.login.take(100), trusted, now.toDateTime()).update()
    }

    // before보다 먼저 접수해 기다리는 것을 분류하지 않기로 한다. 모델을 호출한 적이 없으면 지우고, 있으면 쓴 금액이 적혀 있어 남긴다.
    fun dropWaiting(projectId: ProjectId, reason: String, before: Instant) {
        jdbcClient.sql("delete from issue_triage where project_id = ? and status = 'WAITING' and created_at < ? and charged_usd is null and estimated_cost_usd is null and attempts = 0")
            .params(projectId.value, before.toDateTime()).update()
        jdbcClient.sql("update issue_triage set status = 'SKIPPED', failure_reason = ?, next_attempt_at = null where project_id = ? and status = 'WAITING' and created_at < ?")
            .params(reason, projectId.value, before.toDateTime()).update()
    }

    // 닫혀서 넘어갔던 이슈 가운데 numbers에 있는 것을 다시 기다리게 한다.
    // 저장소에 권한이 없는 사람도 자기 이슈는 닫았다가 다시 열 수 있다. 그때마다 모델을 호출하고 담당자를 부르지 않게, 그런 이슈는 startedBefore보다 먼저 분류한 것만 다시 한다. 답을 받고 아직 분류하지 않은 것은 바로 한다.
    fun reviveClosed(projectId: ProjectId, numbers: Collection<Int>, startedBefore: Instant, now: Instant) {
        if (numbers.isEmpty()) return
        jdbcClient.sql(
            """
            update issue_triage set status = 'WAITING', failure_reason = null, finished_at = null, revived_at = :now
             where project_id = :project and issue_number in (:numbers) and status = 'CLOSED' and (trusted or answered or started_at is null or started_at < :startedBefore)
            """,
        ).param("project", projectId.value).param("numbers", numbers).param("startedBefore", startedBefore.toDateTime()).param("now", now.toDateTime()).update()
    }

    // 지금 분류할 이슈가 있는 프로젝트. 이슈 자동 처리를 켠 것만 찾는다(끄면 since가 null이다). 마지막으로 분류한 지 오래된 것부터라, 이슈가 많은 프로젝트가 다른 프로젝트를 막지 않는다.
    fun findDueProjects(now: Instant): List<ProjectId> = jdbcClient.sql(
        """
        select t.project_id from issue_triage t join project_issue_flow f on f.project_id = t.project_id
         where t.status = 'WAITING' and (t.next_attempt_at is null or t.next_attempt_at <= ?) and t.created_at >= f.since
         group by t.project_id order by (select max(x.started_at) from issue_triage x where x.project_id = t.project_id), min(t.created_at), t.project_id
        """,
    ).param(now.toDateTime()).query { row, _ -> ProjectId(row.getString(1)) }.list()

    // 그 프로젝트에서 지금 분류할 수 있는 이슈. 사람이 질문에 답한 것, 이미 시작했던 것, 저장소에 권한이 있는 사람이 등록한 것, 먼저 등록한 것의 순서다.
    // 답한 것은 상한이 찼어도 찾는다. 답을 반영해 다시 분류한다고 이미 알렸다. startedSince부터 시작했던 것은 하루 상한에 이미 들어 있어 늘 찾는다. 새로 시작하는 것은 상한이 남은 쪽만 찾는다.
    fun findNext(projectId: ProjectId, now: Instant, startedSince: Instant, allowsTrusted: Boolean, allowsOutside: Boolean): IssueTriage? = jdbcClient.sql(
        """
        select * from issue_triage where project_id = :project and status = 'WAITING' and (next_attempt_at is null or next_attempt_at <= :now)
           and created_at >= (select f.since from project_issue_flow f where f.project_id = :project)
           and (answered or started_at >= :startedSince or (trusted and :allowsTrusted) or (not trusted and :allowsOutside))
         order by answered desc, coalesce(started_at >= :startedSince, false) desc, trusted desc, issue_number limit 1
        """,
    ).param("project", projectId.value).param("now", now.toDateTime()).param("startedSince", startedSince.toDateTime()).param("allowsTrusted", allowsTrusted).param("allowsOutside", allowsOutside)
        .query { row, _ -> toTriage(row) }.optional().orElse(null)

    // 아직 기다리는 것이면 잠그고 true를 돌려준다.
    fun lockWaiting(id: TriageId): Boolean = jdbcClient.sql("select id from issue_triage where id = ? and status = 'WAITING' for update").param(id.value).query(String::class.java).optional().isPresent

    // 다른 트랜잭션이 끝나기를 기다려 잠근다.
    fun lock(id: TriageId) {
        jdbcClient.sql("select id from issue_triage where id = ? for update").param(id.value).query(String::class.java).optional()
    }

    // 사람이 답했다. 끝난 분류를 처음부터 다시 한다. 쓴 비용은 남긴다. 그사이 닫혔거나 이미 다시 기다리면 그대로 둔다.
    fun reopen(id: TriageId) {
        jdbcClient.sql("update issue_triage set answered = true where id = ?").param(id.value).update()
        jdbcClient.sql("update issue_triage set status = 'WAITING', attempts = 0, next_attempt_at = null, failure_reason = null, labeled_at = null, finished_at = null where id = ? and status in ('DONE', 'FAILED')").param(id.value).update()
    }

    // 답을 기다리는 사이에 이슈가 닫혔다. 다시 열면 처음부터 분류한다(reviveClosed).
    fun closeAsked(id: TriageId, reason: String, now: Instant) {
        jdbcClient.sql("update issue_triage set status = 'CLOSED', attempts = 0, failure_reason = ?, labeled_at = null, finished_at = ? where id = ? and status in ('DONE', 'FAILED')").params(reason, now.toDateTime(), id.value).update()
    }

    fun start(id: TriageId, assignment: AgentAssignment, now: Instant) {
        jdbcClient.sql("update issue_triage set status = 'RUNNING', attempts = attempts + 1, next_attempt_at = null, model = ?, resource_name = ?, reserved_usd = ?, started_at = ?, finished_at = null where id = ?")
            .params(listOf(assignment.agent.profile.model, assignment.reservation.resource.name, assignment.reservation.usd, now.toDateTime(), id.value)).update()
    }

    // 분류를 마쳤다. 쓴 비용은 앞의 실행에 더한다.
    fun complete(id: TriageId, result: TriageResult, spending: TriageSpending, now: Instant) = end(
        id, spending, now, "status = 'DONE', answered = false, kind = :kind, grade = :grade, decision = :decision, reason = :reason, duplicate_of = :duplicateOf, lacks_criteria = :lacksCriteria, failure_reason = null",
        mapOf("kind" to result.kind.name, "grade" to result.grade.name, "decision" to result.decision.name, "reason" to result.reason, "duplicateOf" to result.duplicateOf, "lacksCriteria" to result.lacksCriteria),
    )

    // 분류하지 못했고 다시 하지 않는다.
    fun fail(id: TriageId, reason: String, spending: TriageSpending, now: Instant) = end(id, spending, now, "status = 'FAILED', answered = false, failure_reason = :reason", mapOf("reason" to shorten(reason)))

    // 모델을 호출하기 전에 이슈가 닫혔다. 호출한 횟수에서 이번 것을 뺀다. 앞에서도 호출한 적이 없으면 하루 상한에도 넣지 않는다.
    fun close(id: TriageId, reason: String, now: Instant) = end(
        id, TriageSpending.NONE, now, "status = 'CLOSED', failure_reason = :reason, started_at = if(attempts = 1 and charged_usd is null, null, started_at), attempts = attempts - 1", mapOf("reason" to reason),
    )

    // 나중에 다시 한다. counts가 false면 모델을 호출한 횟수에서 이번 것을 뺀다.
    fun postpone(id: TriageId, reason: String, until: Instant, counts: Boolean, spending: TriageSpending, now: Instant) = end(
        id, spending, now, "status = 'WAITING', failure_reason = :reason, next_attempt_at = :until, attempts = attempts - :uncounted",
        mapOf("reason" to shorten(reason), "until" to until.toDateTime(), "uncounted" to if (counts) 0 else 1),
    )

    // 추정 비용과 예산에서 뺄 금액은 앞의 것에 더한다. 모르면 그대로 둔다.
    private fun end(id: TriageId, spending: TriageSpending, now: Instant, change: String, values: Map<String, Any?>) {
        jdbcClient.sql(
            """
            update issue_triage set $change, finished_at = :now, reserved_usd = null,
                estimated_cost_usd = coalesce(estimated_cost_usd + :estimated, :estimated, estimated_cost_usd), charged_usd = coalesce(charged_usd + :charged, :charged, charged_usd)
             where id = :id and status = 'RUNNING'
            """,
        ).params(values).param("now", now.toDateTime()).param("estimated", spending.estimatedUsd).param("charged", spending.chargedUsd).param("id", id.value).update()
    }

    // 자원을 지금 쓸 수 없다. 이 프로젝트에서 기다리는 것을 모두 그때까지 미룬다.
    fun postponeProject(projectId: ProjectId, reason: String, until: Instant) {
        jdbcClient.sql("update issue_triage set failure_reason = :reason, next_attempt_at = :until where project_id = :project and status = 'WAITING' and (next_attempt_at is null or next_attempt_at < :until)")
            .param("project", projectId.value).param("reason", reason).param("until", until.toDateTime()).update()
    }

    // 서버가 끝을 저장하지 못한 채 멈춘 것. 한 thread만 분류하므로, 그 thread가 새로 시작하기 전에 부르면 RUNNING은 모두 끊긴 것이다.
    fun findRunning(): List<IssueTriage> = jdbcClient.sql("select * from issue_triage where status = 'RUNNING'").query { row, _ -> toTriage(row) }.list()

    // 끊긴 것을 until부터 다시 한다. 쓴 양을 모르므로 예약한 금액을 모두 쓴 것으로 센다.
    fun release(id: TriageId, reason: String, until: Instant, now: Instant) = endInterrupted(id, "WAITING", reason, until, now)

    // 여러 번 끊겨 다시 하지 않는다. 금액은 위와 같이 센다.
    fun giveUp(id: TriageId, reason: String, now: Instant) = endInterrupted(id, "FAILED", reason, until = null, now)

    private fun endInterrupted(id: TriageId, status: String, reason: String, until: Instant?, now: Instant) {
        jdbcClient.sql(
            """
            update issue_triage set answered = answered and ? = 'WAITING', status = ?, failure_reason = ?, next_attempt_at = ?, finished_at = ?, charged_usd = if(reserved_usd is null, charged_usd, coalesce(charged_usd, 0) + reserved_usd), reserved_usd = null
             where id = ? and status = 'RUNNING'
            """,
        ).params(listOf(status, status, reason, until?.toDateTime(), now.toDateTime(), id.value)).update()
    }

    // 분류는 끝났지만 아직 GitHub에 라벨을 붙이지 않은 것. since 뒤에 끝난 것만, 라벨을 붙일 수 있는 프로젝트에서만 찾는다.
    fun findUnlabeled(since: Instant): List<IssueTriage> = jdbcClient.sql(
        """
        select t.* from issue_triage t join project p on p.id = t.project_id
         where t.status in ('DONE', 'FAILED') and t.labeled_at is null and t.finished_at >= ? and p.state not in ('BLOCKED', 'ARCHIVED')
         order by t.finished_at limit 100
        """,
    ).param(since.toDateTime()).query { row, _ -> toTriage(row) }.list()

    // triage를 읽은 뒤에 사람이 답해 다시 분류하기로 했으면 그대로 둔다. 새 결과의 라벨을 붙여야 한다.
    fun markLabeled(triage: IssueTriage, now: Instant) {
        jdbcClient.sql("update issue_triage set labeled_at = ? where id = ? and status in ('DONE', 'FAILED') and finished_at <=> ?").params(listOf(now.toDateTime(), triage.id.value, triage.finishedAt?.toDateTime())).update()
    }

    fun findByIssue(projectId: ProjectId, number: Int): IssueTriage? =
        jdbcClient.sql("select * from issue_triage where project_id = ? and issue_number = ?").params(projectId.value, number).query { row, _ -> toTriage(row) }.optional().orElse(null)

    fun find(id: TriageId): IssueTriage? = jdbcClient.sql("select * from issue_triage where id = ?").param(id.value).query { row, _ -> toTriage(row) }.optional().orElse(null)

    // 모델의 API가 보낸 오류는 길 수 있다. 저장하지 못하면 분류하는 중으로 남아 끝없이 되풀이한다.
    private fun shorten(reason: String): String = reason.take(MAX_REASON_LENGTH).dropLastWhile { it.isHighSurrogate() }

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
            revivedAt = row.instant("revived_at"),
        )
    }

    private fun toResult(row: ResultSet) = TriageResult(
        kind = IssueLabel.valueOf(row.getString("kind")),
        grade = MergeGrade.valueOf(row.getString("grade")),
        decision = TriageDecision.valueOf(row.getString("decision")),
        reason = row.getString("reason"),
        duplicateOf = row.getInt("duplicate_of").takeUnless { row.wasNull() },
        lacksCriteria = row.getBoolean("lacks_criteria"),
    )

    companion object {
        // failure_reason의 길이.
        private const val MAX_REASON_LENGTH = 1000
    }
}
