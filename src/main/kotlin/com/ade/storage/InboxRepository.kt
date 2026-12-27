package com.ade.storage

import com.ade.domain.AutoMergeState
import com.ade.domain.InboxCounts
import com.ade.domain.InquiryId
import com.ade.domain.ProjectId
import com.ade.domain.ProjectStop
import com.ade.domain.StoppedProject
import com.ade.domain.TaskId
import com.ade.domain.WorkspaceId
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Repository

// Data Access 레이어. 사람을 기다리는 것을 세고 찾는다. 셀 때와 찾을 때 같은 조건을 쓴다. 찾는 것은 모두 오래 기다린 것부터다.
// workspace가 없으면(ade.mode=local) 거르지 않고, 있으면 그 작업 공간에서 보관하지 않은 프로젝트의 것만이다. 프로젝트로 옮기지 않은 기록은 바꿀 수 없어 넣지 않는다.
@Repository
class InboxRepository(
    private val jdbcClient: JdbcClient,
) {
    fun count(workspace: WorkspaceId?): InboxCounts = jdbcClient.sql(
        """
        select (select count(*) from ${inquiries(workspace)}) as questions, (select count(*) from ${analyses(workspace)}) as undecided,
               (select count(*) from ${projects(workspace)}) as projects, (select count(*) from ${stoppedTasks(workspace)}) as tasks,
               (select count(*) from ${reviews(workspace)}) as reviews
        """,
    ).param("workspace", workspace?.value)
        .query { row, _ -> InboxCounts(row.getInt("questions"), row.getInt("undecided"), row.getInt("projects"), row.getInt("tasks"), row.getInt("reviews")) }.single()

    fun findInquiries(workspace: WorkspaceId?, limit: Int): List<InquiryId> =
        jdbcClient.sql("select q.id from ${inquiries(workspace)} order by q.asked_at, q.id limit :limit").param("workspace", workspace?.value).param("limit", limit)
            .query(Long::class.java).list().filterNotNull().map { InquiryId(it) }

    fun findStoppedTasks(workspace: WorkspaceId?, limit: Int): List<TaskId> = tasks("${stoppedTasks(workspace)} order by t.updated_at, t.id", workspace, limit)

    fun findReviews(workspace: WorkspaceId?, limit: Int): List<TaskId> = tasks("${reviews(workspace)} order by coalesce(p.after_since, p.opened_at), t.id", workspace, limit)

    fun findStoppedProjects(workspace: WorkspaceId?, limit: Int): List<StoppedProject> =
        jdbcClient.sql("select * from ${projects(workspace)} order by stopped.since, stopped.id limit :limit").param("workspace", workspace?.value).param("limit", limit).query { row, _ ->
            StoppedProject(ProjectId(row.getString("id")), ProjectStop.valueOf(row.getString("stop")), row.getString("reason"), checkNotNull(row.instant("since")))
        }.list()

    private fun tasks(from: String, workspace: WorkspaceId?, limit: Int): List<TaskId> =
        jdbcClient.sql("select t.id from $from limit :limit").param("workspace", workspace?.value).param("limit", limit).query(String::class.java).list().filterNotNull().map { TaskId(it) }

    private fun inquiries(workspace: WorkspaceId?): String = "inquiry q where q.status = 'OPEN' and ${ProjectSql.active("q", workspace)}"

    private fun analyses(workspace: WorkspaceId?): String = "analysis a where a.id in (${ProjectSql.UNDECIDED}) and ${ProjectSql.active("a", workspace)}"

    // 고치다 실패했어도 PR이 이미 끝났거나, 실패한 뒤 같은 일을 다른 작업이 맡았으면 할 일이 없다.
    // 앞의 작업이 실패해 여기에 있으면 뒤의 작업은 넣지 않는다. 앞의 것을 취소했거나, 바꿀 것이 없다는데 확인하지 못했거나, 그 PR이 닫혔거나, 앞의 일을 다른 작업이 맡았는데 아직 옛것을 기다리면 넣는다(PriorTask.isStopped).
    // Goal의 작업은 실패해도 Goal이 다시 하거나 사람에게 묻는다(GoalAdvancer). Goal이 끝났거나 멈췄는데 PR이 열려 있을 때만 넣는다.
    private fun stoppedTasks(workspace: WorkspaceId?): String =
        """
        task t left join pull_request p on p.task_id = t.id left join task prior on prior.id = t.after_task_id left join pull_request prior_pr on prior_pr.task_id = t.after_task_id
         where ${ProjectSql.active("t", workspace)}
           and (t.goal_id is null or (p.state = 'OPEN' and t.goal_id in (select g.id from goal g where g.status in ('DONE', 'STOPPED'))))
           and ((t.status = 'FAILED' and (p.state = 'OPEN' or (p.task_id is null and not exists (${replacing("t")}))))
             or (t.status = 'QUEUED' and (prior_pr.state = 'CLOSED' or (prior_pr.task_id is null and (prior.status = 'CANCELED' or prior.no_change_result in ${TaskSql.UNDECIDED} or (prior.status = 'FAILED' and exists (${replacing("prior")})))))))
        """

    // 자동 병합이 꺼졌거나 사람에게 넘긴 열린 PR. 고치다 취소한 것은 자동 병합도 보지 않는다(AutoMerger). CI가 도는 동안은 결과를 기다린다.
    // 켜져 있어도 사람을 기다리는 것이 있다. CI를 더 고치지 않거나(CiFixStarter. 고치기를 시작하면 바로 PR_OPENED가 아니다), 기준 branch의 CI가 실패해 있거나, GitHub에서 PR을 읽지 못하고 있다.
    // 읽지 못하고 있는 것은 한 시간 넘게 그 PR의 상태를 적지 못한 것으로 안다. 고치기가 막 끝났으면 다시 읽을 때까지 기다린다.
    // 스스로 병합했는데 GitHub가 아직 열려 있다고 답한 PR은 할 일이 없다.
    // 일을 맡지 않는 프로젝트의 PR은 GitHub에서 읽지 않아(PullRequestRepository.findToTrack) 이미 병합했을 수 있으므로 넣지 않는다.
    // 병합한 뒤 기준 branch의 CI가 깨진 PR도 넣는다. 스스로 병합해 자동 병합까지 멈춘 것은 그 프로젝트의 줄이 이미 알린다(projects).
    private fun reviews(workspace: WorkspaceId?): String =
        """
        (select task_id from pull_request where state = 'OPEN' union select task_id from pull_request where after_status = 'FAILED' and after_next_check_at is not null) candidate
          join pull_request p on p.task_id = candidate.task_id join task t on t.id = p.task_id left join project_auto_merge rule on rule.project_id = t.project_id left join auto_merge progress on progress.task_id = t.id
         where ${ProjectSql.active("t", workspace)} and ${if (workspace == null) "true" else "t.project_id in (${ProjectSql.READY_IDS})"}
           and ((${PullRequestSql.BROKEN_BASE} and not (progress.after_status is not null and rule.halted_reason is not null))
           or (p.state = 'OPEN' and (p.ci_status is null or p.ci_status <> 'RUNNING') and not coalesce(progress.status = 'MERGED', false)
           and (t.status = 'CANCELED' or (t.status = 'PR_OPENED' and (not coalesce(rule.enabled, false) or (rule.goal_only and t.goal_id is null) or p.ci_status = 'FAILED'
             or progress.status = 'HELD' or progress.reason = '${AutoMergeState.BASE_FAILED}'
             or greatest(coalesce(progress.updated_at, p.opened_at), t.updated_at) < utc_timestamp(6) - interval 1 hour)))))
        """

    // 막은 때와 자동 병합을 멈춘 때는 마지막으로 그렇게 한 기록에서 찾는다. 규칙의 updated_at은 멈춘 뒤에 사람이 규칙을 저장해도 바뀐다.
    private fun projects(workspace: WorkspaceId?): String =
        """
        (select b.id, 'BLOCKED' as stop, b.blocked_reason as reason,
                coalesce((select max(done.created_at) from project_audit done where done.project_id = b.id and done.action = 'BLOCK'), b.created_at) as since
           from project b where b.state = 'BLOCKED' and ${owned("b", workspace)}
         union all
         select h.id, 'AUTO_MERGE_HALTED', rule.halted_reason,
                coalesce((select max(done.created_at) from project_audit done where done.project_id = h.id and done.action = 'AUTO_MERGE_HALTED' and done.detail = rule.halted_reason), rule.updated_at)
           from project h join project_auto_merge rule on rule.project_id = h.id where rule.halted_reason is not null and h.state <> 'ARCHIVED' and ${owned("h", workspace)}) stopped
        """

    // 프로젝트는 app에만 있다.
    private fun owned(alias: String, workspace: WorkspaceId?): String = if (workspace == null) "false" else "$alias.workspace_id = :workspace"

    // 멈춘 작업(stopped)의 일을 대신 맡은 작업. TaskSequencer.replaces와 같아야 한다. 이슈 전체를 맡긴 작업의 scope는 비어 있다.
    private fun replacing(stopped: String): String =
        """
        select 1 from task other left join pull_request other_pr on other_pr.task_id = other.id
         where other.repo_key = $stopped.repo_key and other.issue_number = $stopped.issue_number and other.base_branch = $stopped.base_branch and other.id <> $stopped.id
           and (other.scope = $stopped.scope or $stopped.scope = '' or (other.scope = '' and not $OTHER_STOPPED))
           and (other.updated_at > $stopped.updated_at or not ($OTHER_STOPPED or other.status = 'NO_CHANGES' or coalesce(other_pr.state = 'MERGED', false)))
        """

    companion object {
        // PriorTask.isStopped와 같아야 한다.
        private const val OTHER_STOPPED = "coalesce(other_pr.state = 'CLOSED', other.status in ('FAILED', 'CANCELED') or coalesce(other.no_change_result in ${TaskSql.UNDECIDED}, false))"
    }
}
