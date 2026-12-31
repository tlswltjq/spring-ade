package com.ade.storage

import com.ade.domain.AfterMerge
import com.ade.domain.AutoMergeCounts
import com.ade.domain.AutoMergePolicy
import com.ade.domain.AutoMergeState
import com.ade.domain.AutoMergeStatus
import com.ade.domain.InquiryId
import com.ade.domain.MergeMethod
import com.ade.domain.MergeScope
import com.ade.domain.ReviewMode
import com.ade.domain.ProjectId
import com.ade.domain.TaskId
import java.sql.ResultSet
import java.time.Instant
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Repository

// Data Access 레이어. 자동 병합의 규칙과 PR마다의 진행의 저장소다. table project_auto_merge와 auto_merge를 읽고 쓴다.
@Repository
class AutoMergeRepository(
    private val jdbcClient: JdbcClient,
) {
    // 저장한 적이 없으면 꺼져 있는 기본값이다.
    fun findPolicy(id: ProjectId): AutoMergePolicy =
        jdbcClient.sql("select * from project_auto_merge where project_id = ?").param(id.value).query { row, _ -> toPolicy(row) }.optional().orElse(AutoMergePolicy.DEFAULT)

    // 규칙이나 밖에서 연 PR을 맡는 범위를 마지막으로 저장한 때. 저장한 적이 없으면 없다.
    fun findPolicyChangedAt(id: ProjectId): Instant? =
        jdbcClient.sql("select updated_at from project_auto_merge where project_id = ?").param(id.value).query { row, _ -> row.instant("updated_at") }.optional().orElse(null)

    // 저장한 적이 없는 프로젝트는 나오지 않는다.
    fun findPolicies(ids: List<ProjectId>): Map<ProjectId, AutoMergePolicy> =
        if (ids.isEmpty()) emptyMap()
        else jdbcClient.sql("select * from project_auto_merge where project_id in (:ids)").param("ids", ids.map { it.value }).query { row, _ -> ProjectId(row.getString("project_id")) to toPolicy(row) }.list().toMap()

    fun savePolicy(id: ProjectId, policy: AutoMergePolicy, now: Instant) {
        jdbcClient.sql(
            """
            insert into project_auto_merge (project_id, mode, goal_only, scope, decision_maker, halted_reason, reviewer, merge_method, max_files, max_lines, protected_paths, version, updated_at)
            values (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?) as new
            on duplicate key update mode = new.mode, goal_only = new.goal_only, scope = new.scope, decision_maker = new.decision_maker, halted_reason = new.halted_reason, reviewer = new.reviewer, merge_method = new.merge_method, max_files = new.max_files, max_lines = new.max_lines,
                protected_paths = new.protected_paths, version = new.version, updated_at = new.updated_at
            """,
        ).params(
            listOf(id.value, policy.mode.name, policy.goalOnly, policy.scope.name, policy.decisionMaker, policy.haltedReason, policy.reviewer, policy.method.name, policy.maxFiles, policy.maxLines, policy.protectedPaths.joinToString("\n"), policy.version, now.toDateTime()),
        ).update()
    }

    // 모든 프로젝트에서 PR을 리뷰하지 않는다. 자동 병합하던 프로젝트의 수를 돌려준다. reason은 그 프로젝트와 이미 병합을 멈춘 프로젝트에만 적는다.
    fun turnOffAll(reason: String, now: Instant): Int {
        // version이 0이면 적힌 보호 경로 대신 지금의 기본값을 쓴다(toPolicy). 번호를 올리기 전에 그것을 적는다.
        jdbcClient.sql(
            "update project_auto_merge set mode = 'OFF', halted_reason = if(halted_reason is null, null, ?), protected_paths = if(version = 0, ?, protected_paths), version = version + 1, updated_at = ? where mode = 'REVIEW'",
        ).params(reason, AutoMergePolicy.DEFAULT.protectedPaths.joinToString("\n"), now.toDateTime()).update()
        return jdbcClient.sql("update project_auto_merge set mode = 'OFF', halted_reason = ?, version = version + 1, updated_at = ? where mode = 'MERGE'").params(reason, now.toDateTime()).update()
    }

    fun find(id: TaskId): AutoMergeState? = jdbcClient.sql("select * from auto_merge where task_id = ?").param(id.value).query { row, _ -> toState(row) }.optional().orElse(null)

    fun findAll(ids: List<TaskId>): List<AutoMergeState> =
        if (ids.isEmpty()) emptyList() else jdbcClient.sql("select * from auto_merge where task_id in (:ids)").param("ids", ids.map { it.value }).query { row, _ -> toState(row) }.list()

    // 앞에서 알리고 물은 것을 잊는다. 같은 commit이어도 다시 보게 한다.
    fun forgetNotified(id: TaskId) {
        jdbcClient.sql("update auto_merge set notified = null, inquiry_id = null where task_id = ?").param(id.value).update()
    }

    // 밖에서 연 PR을 어디까지 맡을지 바꿨다. 알린 뒤 그대로인 PR도 바로 다시 보게 한다. 같은 댓글을 또 달지는 않는다(Reply.once).
    fun forgetNotifiedOutside(id: ProjectId) {
        jdbcClient.sql("update auto_merge a join task t on t.id = a.task_id set a.notified = null where t.project_id = ? and t.kind = 'REVIEW' and a.status in ('HELD', 'RETURNED')").param(id.value).update()
    }

    // 밖에서 연 PR이 병합하지 않고 닫혔거나, ADE가 연 PR의 실패한 작업을 사람이 그만뒀다. 다시 열거나 이어서 해도 잊지 않는다(AutoMergeState.closedAt).
    // 자동 병합이 아직 보지 않은 ADE의 PR이면 새로 적는다. 자동 병합을 나중에 켜도 그만두기 전의 Approve로 병합하지 않는다.
    fun markClosed(id: TaskId, now: Instant) {
        if (jdbcClient.sql("update auto_merge set closed_at = ? where task_id = ?").params(now.toDateTime(), id.value).update() > 0) return
        jdbcClient.sql(
            """
            insert into auto_merge (task_id, status, head_commit, head_since, reason, policy_version, updated_at, closed_at)
            select p.task_id, 'HELD', coalesce(p.head_commit, ''), ?, '작업을 그만뒀습니다.', 0, ?, ? from pull_request p join task t on t.id = p.task_id where p.task_id = ? and p.state = 'OPEN' and t.kind <> 'REVIEW'
            """,
        ).params(now.toDateTime(), now.toDateTime(), now.toDateTime(), id.value).update()
    }

    // closedAt은 바꾸지 않는다(markClosed).
    fun save(state: AutoMergeState) {
        jdbcClient.sql(
            """
            insert into auto_merge (task_id, status, head_commit, earlier_heads, head_since, reason, notified, inquiry_id, policy_version, merge_commit, after_status, next_check_at, updated_at)
            values (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?) as new
            on duplicate key update status = new.status, head_commit = new.head_commit, earlier_heads = new.earlier_heads, head_since = new.head_since, reason = new.reason, notified = new.notified, inquiry_id = new.inquiry_id,
                policy_version = new.policy_version, merge_commit = new.merge_commit, after_status = new.after_status, next_check_at = new.next_check_at, updated_at = new.updated_at
            """,
        ).params(
            with(state) { listOf(taskId.value, status.name, headCommit, earlierHeads.joinToString("\n").ifEmpty { null }, headSince.toDateTime(), reason, notified, inquiryId?.value, policyVersion, mergeCommit, after?.name, updatedAt.takeIf { after != null }?.toDateTime(), updatedAt.toDateTime()) },
        ).update()
    }

    // 그 프로젝트에서 지금 병합하려는 다른 PR이 있는지. CI가 실패했거나 작업이 멈췄으면 사람을 기다릴 수 있어 세지 않는다.
    // 충돌을 푸는 중이면 CI를 보지 않는다. 풀기 전의 commit에서 돈 것이다.
    // 속한 Goal이 멈췄거나 상한에 닿았어도 그렇다. 병합하지 않기로 규칙을 바꿔 더는 보지 않는 것도 그렇다. 다만 이미 병합을 시켰으면(MERGING) 끝났는지 알 때까지 센다.
    // 그 병합을 다시 시키지 않으므로, 오래 답이 없으면 하지 못한 것으로 본다(MergeSender.MERGE_FORGOTTEN).
    // 최종 결정권자가 Approve한 것(inquiry_id)은 작업이 실패했거나 취소됐어도 센다.
    // 밖에서 연 PR은 리뷰를 취소하거나 끝내지 못한 뒤에도 사람이 병합하라고 할 수 있어 작업의 상태를 보지 않는다. 볼 때마다 때를 새로 적으므로, 오래 그대로면 읽다가 거듭 실패하는 것이다. 그 하나가 다른 PR을 모두 막지 않게 세지 않는다.
    fun hasOtherActive(id: ProjectId, except: TaskId): Boolean = jdbcClient.sql(
        """
        select count(*) from auto_merge a join task t on t.id = a.task_id join pull_request p on p.task_id = a.task_id join project_auto_merge rule on rule.project_id = t.project_id
         where t.project_id = ? and a.task_id <> ? and a.status in ('ACTIVE', 'MERGING') and p.state = 'OPEN'
           and (p.ci_status is null or p.ci_status in ('RUNNING', 'PASSED')
             or exists (select 1 from task_fix f where f.task_id = t.id and f.fix_number = t.fix_number and f.kind = 'CONFLICT' and f.result is null)) and (t.kind = 'REVIEW' or a.inquiry_id is not null or t.status in ('PR_OPENED', 'QUEUED', 'RUNNING'))
           and ((a.status = 'MERGING' and a.updated_at > utc_timestamp(6) - interval 1 hour)
             or (${TaskSql.GOAL_READY} and rule.mode = 'MERGE' and (not rule.goal_only or t.goal_id is not null) and (t.kind <> 'REVIEW' or a.updated_at > utc_timestamp(6) - interval 1 hour)))
        """,
    ).params(id.value, except.value).query(Int::class.java).single() > 0

    // 밖에서 연 PR 가운데 병합하는 중인 것과, 병합할 차례를 기다리는 것. 기다리는 것은 지금의 commit을 먼저 본 것부터다.
    fun findOutsideLine(): List<TaskId> = jdbcClient.sql(
        """
        select a.task_id from auto_merge a join task t on t.id = a.task_id join pull_request p on p.task_id = a.task_id
         where t.kind = 'REVIEW' and p.state = 'OPEN' and (a.status in ('ACTIVE', 'MERGING') or (a.status = 'WAITING' and a.reason in (?, ?)))
         order by a.status = 'WAITING', a.head_since, a.task_id
        """,
    ).params(AutoMergeState.MERGE_SOON, AutoMergeState.MERGE_NEXT).query { row, _ -> TaskId(row.getString("task_id")) }.list()

    // since 뒤에 병합해 그 뒤의 CI를 아직 모르는 것이 있는지.
    fun isWatching(id: ProjectId, since: Instant): Boolean =
        jdbcClient.sql("select count(*) from auto_merge a join task t on t.id = a.task_id where t.project_id = ? and a.after_status = 'WATCHING' and a.updated_at > ?")
            .params(id.value, since.toDateTime()).query(Int::class.java).single() > 0

    // 병합한 뒤의 CI를 아직 모르거나, 되돌리는 PR을 아직 열지 않은 것. 일을 맡지 않는 프로젝트의 것은 보지 않는다. 본 지 오래된 것부터다.
    fun findToWatch(now: Instant, limit: Int): List<AutoMergeState> = jdbcClient.sql(
        """
        select a.* from auto_merge a join task t on t.id = a.task_id
         where a.next_check_at <= ? and (a.after_status = 'WATCHING' or (a.after_status = 'FAILED' and a.revert_url is null and a.revert_failure is null)) and t.project_id in (${ProjectSql.READY_IDS})
         order by a.next_check_at limit ?
        """,
    ).params(now.toDateTime(), limit).query { row, _ -> toState(row) }.list()

    // 보았다. 아직 할 것이 남았으면 다음에 다시 본다.
    fun markWatched(id: TaskId, now: Instant) {
        jdbcClient.sql("update auto_merge set next_check_at = ?, failing_since = null where task_id = ?").params(now.toDateTime(), id.value).update()
    }

    // 하지 못했다. until에 다시 본다. 언제부터 하지 못하고 있는지 돌려준다.
    fun postpone(id: TaskId, now: Instant, until: Instant): Instant {
        jdbcClient.sql("update auto_merge set next_check_at = ?, failing_since = coalesce(failing_since, ?) where task_id = ?").params(until.toDateTime(), now.toDateTime(), id.value).update()
        return jdbcClient.sql("select failing_since from auto_merge where task_id = ?").param(id.value).query { row, _ -> checkNotNull(row.instant("failing_since")) }.single()
    }

    fun saveAfter(id: TaskId, after: AfterMerge) {
        jdbcClient.sql("update auto_merge set after_status = ? where task_id = ?").params(after.name, id.value).update()
    }

    fun saveRevert(id: TaskId, url: String?, failure: String?) {
        jdbcClient.sql("update auto_merge set revert_url = ?, revert_failure = ? where task_id = ?").params(listOf(url, failure, id.value)).update()
    }

    // 밖에서 연 PR은 따로 센다. 판정만 하고 사람이 병합한 것이 들면, ADE가 연 PR을 얼마나 스스로 병합했는지 알 수 없다.
    fun count(id: ProjectId): AutoMergeCounts = jdbcClient.sql(
        """
        select count(case when t.kind <> 'REVIEW' then 1 end) as merged, count(case when t.kind <> 'REVIEW' and a.status = 'MERGED' then 1 end) as by_server,
               count(case when t.kind <> 'REVIEW' and a.after_status = 'PASSED' then 1 end) as passed, count(case when t.kind <> 'REVIEW' and a.after_status = 'FAILED' then 1 end) as failed,
               count(case when t.kind <> 'REVIEW' and a.after_status = 'UNKNOWN' then 1 end) as not_known, count(case when t.kind = 'REVIEW' and a.status = 'MERGED' then 1 end) as outside
          from auto_merge a join task t on t.id = a.task_id join pull_request p on p.task_id = a.task_id
         where t.project_id = ? and (p.state = 'MERGED' or a.status = 'MERGED')
        """,
    ).param(id.value).query { row, _ -> AutoMergeCounts(row.getInt("merged"), row.getInt("by_server"), row.getInt("passed"), row.getInt("failed"), row.getInt("not_known"), row.getInt("outside")) }.single()

    // 사람에게 넘긴 열린 PR. 먼저 넘긴 것부터다. 밖에서 연 PR은 맡지 않기로 했으면 할 일이 아니다(TurnSql과 같다).
    fun findHeld(id: ProjectId, limit: Int): List<AutoMergeState> = jdbcClient.sql(
        """
        select a.* from auto_merge a join task t on t.id = a.task_id join pull_request p on p.task_id = a.task_id left join project_auto_merge rule on rule.project_id = t.project_id
         where t.project_id = ? and a.status = 'HELD' and p.state = 'OPEN' and (t.kind <> 'REVIEW' or coalesce(rule.mode <> 'OFF', false))
         order by a.head_since, a.task_id limit ?
        """,
    ).params(id.value, limit).query { row, _ -> toState(row) }.list()

    // 스스로 병합한 것. 새 것부터다.
    fun findMerged(id: ProjectId, limit: Int): List<AutoMergeState> = jdbcClient.sql(
        "select a.* from auto_merge a join task t on t.id = a.task_id where t.project_id = ? and a.status = 'MERGED' order by a.updated_at desc, a.task_id limit ?",
    ).params(id.value, limit).query { row, _ -> toState(row) }.list()

    private fun toPolicy(row: ResultSet) = AutoMergePolicy(
        mode = ReviewMode.valueOf(row.getString("mode")),
        reviewer = row.getString("reviewer"),
        method = MergeMethod.valueOf(row.getString("merge_method")),
        maxFiles = row.getInt("max_files"),
        maxLines = row.getInt("max_lines"),
        // version이 0이면 밖에서 연 PR만 맡겼고 규칙은 사람이 정한 적이 없다. 그때 적어 둔 기본값이 아니라 지금의 기본값을 쓴다.
        protectedPaths = if (row.getInt("version") == 0) AutoMergePolicy.DEFAULT.protectedPaths else row.getString("protected_paths").lines().filter { it.isNotEmpty() },
        version = row.getInt("version"),
        haltedReason = row.getString("halted_reason"),
        goalOnly = row.getBoolean("goal_only"),
        decisionMaker = row.getString("decision_maker"),
        scope = MergeScope.valueOf(row.getString("scope")),
    )

    private fun toState(row: ResultSet) = AutoMergeState(
        taskId = TaskId(row.getString("task_id")),
        status = AutoMergeStatus.valueOf(row.getString("status")),
        headCommit = row.getString("head_commit"),
        headSince = checkNotNull(row.instant("head_since")),
        reason = row.getString("reason"),
        notified = row.getString("notified"),
        policyVersion = row.getInt("policy_version"),
        mergeCommit = row.getString("merge_commit"),
        updatedAt = checkNotNull(row.instant("updated_at")),
        after = row.getString("after_status")?.let { AfterMerge.valueOf(it) },
        revertUrl = row.getString("revert_url"),
        revertFailure = row.getString("revert_failure"),
        earlierHeads = row.getString("earlier_heads")?.lines().orEmpty(),
        inquiryId = row.getLong("inquiry_id").takeUnless { row.wasNull() }?.let { InquiryId(it) },
        closedAt = row.instant("closed_at"),
    )
}
