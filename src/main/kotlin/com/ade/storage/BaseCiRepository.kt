package com.ade.storage

import com.ade.domain.AdeMode
import com.ade.domain.AfterMerge
import com.ade.domain.MergedPullRequest
import com.ade.domain.Task
import com.ade.domain.TaskId
import java.sql.ResultSet
import java.time.Instant
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Repository

// Data Access 레이어. 병합한 PR의 commit이 기준 branch에서 돈 CI의 저장소다. table pull_request의 merge_commit과 after_로 시작하는 column을 쓴다.
@Repository
class BaseCiRepository(
    private val jdbcClient: JdbcClient,
    mode: AdeMode,
) {
    private val ready: String = if (mode == AdeMode.LOCAL) "true" else "t.project_id in (${ProjectSql.READY_IDS})"

    // 병합한 것을 처음 보았다. 이미 적은 것이 있으면 그대로 둔다. 병합한 commit을 모르면 CI도 알 수 없다.
    fun start(id: TaskId, mergeCommit: String?, since: Instant, now: Instant) {
        jdbcClient.sql("update pull_request set merge_commit = ?, after_status = ?, after_since = ?, after_next_check_at = ? where task_id = ? and after_status is null")
            .params(listOf(mergeCommit, (if (mergeCommit == null) AfterMerge.UNKNOWN else AfterMerge.WATCHING).name, since.toDateTime(), if (mergeCommit == null) null else now.toDateTime(), id.value)).update()
    }

    // nextCheckAt이 없으면 더 보지 않는다.
    fun save(id: TaskId, mergeCommit: String?, status: AfterMerge, since: Instant, nextCheckAt: Instant?) {
        jdbcClient.sql(
            "update pull_request set merge_commit = ?, after_status = ?, after_since = coalesce(after_since, ?), after_next_check_at = ?, after_failing_since = null, after_recovered_at = null where task_id = ?",
        ).params(listOf(mergeCommit, status.name, since.toDateTime(), nextCheckAt?.toDateTime(), id.value)).update()
    }

    // 사람이 병합해 CI를 아직 모르는 것. 서버가 병합한 것은 MergeWatcher가 본다. 볼 때가 먼저 된 것부터다.
    fun findToWatch(now: Instant, limit: Int): List<MergedPullRequest> =
        find("p.after_status = 'WATCHING' and p.after_next_check_at <= ? and not exists (select 1 from auto_merge a where a.task_id = p.task_id and a.after_status is not null)", now, limit)

    // 실패해서 고쳐졌는지 볼 것. 누가 병합했든 든다.
    fun findToRecover(now: Instant, limit: Int): List<MergedPullRequest> = find("p.after_status = 'FAILED' and p.after_next_check_at <= ?", now, limit)

    private fun find(condition: String, now: Instant, limit: Int): List<MergedPullRequest> =
        jdbcClient.sql("select p.task_id, p.merge_commit, p.after_since from pull_request p join task t on t.id = p.task_id where $condition and $ready order by p.after_next_check_at limit ?")
            .params(now.toDateTime(), limit)
            .query { row, _ -> readMerged(row) }.list()

    // 병합하며 기준 branch에 생긴 commit. 모르면 null이다.
    fun findCommit(id: TaskId): String? = jdbcClient.sql("select merge_commit from pull_request where task_id = ?").param(id.value).query { row, _ -> row.getString("merge_commit") }.list().firstOrNull()

    // GitHub에 닿았다. 다음에 볼 때를 적는다. 없으면 더 보지 않는다.
    fun markChecked(id: TaskId, nextCheckAt: Instant?) {
        jdbcClient.sql("update pull_request set after_next_check_at = ?, after_failing_since = null where task_id = ?").params(listOf(nextCheckAt?.toDateTime(), id.value)).update()
    }

    // GitHub에 닿지 못했다. 언제부터 닿지 못하고 있는지 돌려준다.
    fun postpone(id: TaskId, now: Instant, until: Instant): Instant {
        jdbcClient.sql("update pull_request set after_next_check_at = ?, after_failing_since = coalesce(after_failing_since, ?) where task_id = ?").params(until.toDateTime(), now.toDateTime(), id.value).update()
        return jdbcClient.sql("select after_failing_since from pull_request where task_id = ?").param(id.value).query { row, _ -> checkNotNull(row.instant("after_failing_since")) }.single()
    }

    fun recover(id: TaskId, now: Instant) {
        jdbcClient.sql("update pull_request set after_recovered_at = ?, after_next_check_at = null, after_failing_since = null where task_id = ? and after_status = 'FAILED'").params(now.toDateTime(), id.value).update()
    }

    // 그 작업과 같은 기준 branch에 병합해 실패한 채 보기를 그만둔 것. 나중에 병합한 것부터다.
    fun findGivenUp(task: Task, limit: Int): List<MergedPullRequest> =
        jdbcClient.sql(
            "select p.task_id, p.merge_commit, p.after_since from pull_request p join task t on t.id = p.task_id " +
                "where p.after_status = 'FAILED' and p.after_recovered_at is null and p.after_next_check_at is null and p.merge_commit is not null and t.repo_key = ? and t.base_branch = ? and $ready order by p.after_since desc, p.task_id limit ?",
        ).params(task.repository.key, task.baseBranch, limit).query { row, _ -> readMerged(row) }.list()

    private fun readMerged(row: ResultSet) = MergedPullRequest(TaskId(row.getString("task_id")), checkNotNull(row.getString("merge_commit")), checkNotNull(row.instant("after_since")))
}

// 병합한 뒤 기준 branch의 CI가 실패한 PR을 가리는 조건. 사람이 할 일을 셀 때 쓴다.
object PullRequestSql {
    // p는 PR, t는 그 작업이다. 기준 branch 하나가 깨진 것은 할 일 하나다. 깨진 채로 더 병합했으면 가장 먼저 실패한 것만 센다.
    val BROKEN_BASE: String =
        """
        (${broken("p", "t")} and not exists (select 1 from pull_request earlier join task merged on merged.id = earlier.task_id
          where ${broken("earlier", "merged")} and merged.repo_key = t.repo_key and merged.base_branch = t.base_branch and merged.project_id <=> t.project_id
            and (earlier.after_since < p.after_since or (earlier.after_since = p.after_since and earlier.task_id < p.task_id))))
        """

    // 아직 고쳐지지 않았고 서버가 지켜보고 있다. 일주일이 지나면 그만두므로(BaseCiWatcher) 할 일에서도 빠진다.
    // Goal의 것은 Goal이 움직이는 동안 넣지 않는다.
    private fun broken(pullRequest: String, task: String): String =
        "$pullRequest.after_status = 'FAILED' and $pullRequest.after_next_check_at is not null " +
            "and ($task.goal_id is null or $task.goal_id in (select g.id from goal g where g.status in ('DONE', 'STOPPED')))"
}
