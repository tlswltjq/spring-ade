package com.ade.storage

import com.ade.domain.Analysis
import com.ade.domain.AnalysisEntry
import com.ade.domain.AnalysisId
import com.ade.domain.AnalysisStatus
import com.ade.domain.ProjectId
import com.ade.domain.ProjectState
import com.ade.domain.PullRequestState
import com.ade.domain.TaskId
import com.ade.domain.TaskStage
import com.ade.domain.TaskStatus
import com.ade.domain.UndecidedAnalysis
import com.ade.domain.QueueEntry
import com.ade.domain.QueueKind
import com.ade.domain.WorkQueue
import com.ade.domain.WorkspaceId
import java.sql.ResultSet
import java.time.Instant
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Repository

// Data Access 레이어. 프로젝트에 맡긴 작업과 분석을 세고 찾는다. 모두 프로젝트의 id로 찾아 다른 프로젝트의 것이 섞이지 않는다.
// 끝난 작업이 많이 쌓인다. 작업마다 PR을 찾지 않고, 몇 개뿐인 열린 PR에서 거꾸로 찾는다(TaskBoardRepository와 같다).
@Repository
class ProjectWorkRepository(
    private val jdbcClient: JdbcClient,
) {
    // 각 원본에서 조회할 프로젝트를 먼저 제한한다. 현재 회차만 연결해 리뷰와 상위 작업을 한 번만 센다.
    // 대기 중인 분류는 TriageClaimer가 꺼낼 것만 센다. 이슈 자동 처리를 껐거나(since가 null) 켜기 전에 접수한 것은 실행하지 않는다.
    fun readQueue(ids: List<ProjectId>, page: Int): WorkQueue {
        if (ids.isEmpty()) return WorkQueue(emptyList(), page, 0, 0)
        val rows = jdbcClient.sql(
            """
            with work_items as (
              select t.id, t.project_id, t.issue_number, 'TRIAGE' as kind, null as pr_number,
                     t.status = 'RUNNING' as running, t.created_at, t.next_attempt_at
              from issue_triage t left join project_issue_flow flow on flow.project_id = t.project_id
              where t.project_id in (:ids) and (t.status = 'RUNNING' or (t.status = 'WAITING' and t.created_at >= flow.since))
              union all
              select id, project_id, issue_number, 'ANALYSIS', null, status = 'RUNNING', created_at, null
              from analysis where project_id in (:ids) and status in ('QUEUED', 'RUNNING')
              union all
              select t.id, t.project_id, t.issue_number,
                     case when f.kind = 'MERGE_REVIEW' then 'REVIEW' when t.fix_number > 0 then 'FIX' else t.kind end,
                     pr.pr_number, t.status = 'RUNNING', coalesce(f.created_at, t.created_at), null
              from task t
              left join task_fix f on f.task_id = t.id and f.fix_number = t.fix_number
              left join pull_request pr on pr.task_id = t.id
              where t.project_id in (:ids) and t.status in ('QUEUED', 'RUNNING')
            )
            select w.*, g.full_name, sum(w.running) over () as running_count, count(*) over () as total
            from work_items w join project p on p.id = w.project_id join github_repository g on g.id = p.repository_id
            order by w.running desc, w.created_at, w.id limit :size offset :offset
            """.trimIndent(),
        ).param("ids", ids.map { it.value }).param("size", WorkQueue.SIZE).param("offset", page.toLong() * WorkQueue.SIZE)
            .query { row, _ ->
                val entry = QueueEntry(
                    row.getString("id"), ProjectId(row.getString("project_id")), row.getString("full_name"),
                    QueueKind.valueOf(row.getString("kind")), row.getInt("issue_number"), row.getInt("pr_number").takeIf { it > 0 },
                    row.getBoolean("running"), checkNotNull(row.instant("created_at")), row.instant("next_attempt_at"),
                )
                Triple(entry, row.getLong("running_count"), row.getLong("total"))
            }.list()
        val running = rows.firstOrNull()?.second ?: 0L
        return WorkQueue(rows.map { it.first }, page, running, (rows.firstOrNull()?.third ?: 0L) - running)
    }

    fun countStages(ids: List<ProjectId>): Map<ProjectId, Map<TaskStage, Int>> {
        if (ids.isEmpty()) return emptyMap()
        val names: List<String> = ids.map { it.value }
        val reviews: Map<String, Int> = jdbcClient.sql(
            "select t.project_id, count(*) as size from pull_request p join task t on t.id = p.task_id where p.state = 'OPEN' and t.status = 'PR_OPENED' and t.project_id in (:ids) group by t.project_id",
        ).param("ids", names).query { row, _ -> row.getString("project_id") to row.getInt("size") }.list().toMap()
        return jdbcClient.sql("select project_id, status, count(*) as size from task where project_id in (:ids) group by project_id, status").param("ids", names)
            .query { row, _ -> Triple(row.getString("project_id"), TaskStatus.valueOf(row.getString("status")), row.getInt("size")) }.list()
            .flatMap { (id, status, size) ->
                val open: Int = if (status == TaskStatus.PR_OPENED) reviews[id] ?: 0 else 0
                listOf(Triple(id, TaskStage.of(status, PullRequestState.OPEN), open), Triple(id, TaskStage.of(status, null), size - open))
            }
            .groupBy { ProjectId(it.first) }
            .mapValues { (_, counts) -> counts.groupBy({ it.second }, { it.third }).mapValues { it.value.sum() }.filterValues { it > 0 } }
    }

    // 사람이 정할 것이 남은 분석의 수.
    fun countUndecided(ids: List<ProjectId>): Map<ProjectId, Int> =
        if (ids.isEmpty()) emptyMap()
        else jdbcClient.sql("select a.project_id, count(*) as size from analysis a where a.project_id in (:ids) and a.id in ($UNDECIDED) group by a.project_id")
            .param("ids", ids.map { it.value }).query { row, _ -> ProjectId(row.getString("project_id")) to row.getInt("size") }.list().toMap()

    // 맡긴 작업이나 분석이 마지막으로 바뀐 때. 맡긴 것이 없는 프로젝트는 나오지 않는다.
    fun findLastChanges(ids: List<ProjectId>): Map<ProjectId, Instant> =
        if (ids.isEmpty()) emptyMap()
        else jdbcClient.sql(
            """
            select project_id, max(at) as at from (
              select project_id, max(updated_at) as at from task where project_id in (:ids) group by project_id
               union all select project_id, max(coalesce(finished_at, created_at)) from analysis where project_id in (:ids) group by project_id) changed
             group by project_id
            """,
        ).param("ids", ids.map { it.value }).query { row, _ -> ProjectId(row.getString("project_id")) to checkNotNull(row.instant("at")) }.list().toMap()

    // 마지막으로 바뀐 것부터다.
    fun findTasks(id: ProjectId, stage: TaskStage?, size: Int, offset: Long): List<TaskId> = findTasks(listOf(id), stage, size, offset)

    fun findTasks(ids: List<ProjectId>, stage: TaskStage?, size: Int, offset: Long): List<TaskId> =
        if (ids.isEmpty()) emptyList()
        else tasks(
            "select t.id from task t where t.project_id in (:ids) and (${stage?.let { condition(it) } ?: "true"}) order by t.updated_at desc, t.id desc limit :size offset :offset",
            mapOf("ids" to ids.map { it.value }, "size" to size, "offset" to offset),
        )

    // PR을 연 작업. 열린 PR부터, 그 안에서는 새로 연 것부터다.
    fun findTasksWithPullRequest(id: ProjectId, size: Int, offset: Long): List<TaskId> = tasks(
        "select t.id from task t join pull_request p on p.task_id = t.id where t.project_id = :id order by p.state = 'OPEN' desc, p.opened_at desc, t.id desc limit :size offset :offset",
        mapOf("id" to id.value, "size" to size, "offset" to offset),
    )

    // 그 이슈들에 맡긴 작업. 새로 맡긴 것부터다.
    fun findTasksOf(id: ProjectId, issueNumbers: List<Int>): List<TaskId> =
        if (issueNumbers.isEmpty()) emptyList()
        else tasks("select t.id from task t where t.project_id = :id and t.issue_number in (:issues) order by t.created_at desc, t.id desc", mapOf("id" to id.value, "issues" to issueNumbers))

    // 기준 branch가 baseBranch이고, 기다리거나 실행 중이거나 PR이 열려 있는 작업. 고치다 실패했거나 취소했어도 PR은 병합할 수 있다. 이슈의 차례다. 밖에서 연 PR은 다른 작업이 기다릴 수 없어(TaskSubmitter) 뺀다.
    fun findUnfinishedTasks(id: ProjectId, baseBranch: String, size: Int): List<TaskId> = tasks(
        "select t.id from task t where t.project_id = :id and t.base_branch = :branch and t.kind <> 'REVIEW' and (t.id in ($OPEN) or ${UNFINISHED.joinToString(" or ") { "(${condition(it)})" }}) order by t.issue_number, t.created_at limit :size",
        mapOf("id" to id.value, "branch" to baseBranch, "size" to size),
    )

    fun hasTask(id: ProjectId, taskId: TaskId): Boolean =
        jdbcClient.sql("select count(*) from task where id = ? and project_id = ?").params(taskId.value, id.value).query(Int::class.java).single() > 0

    // 그 이슈들의 분석. 새로 맡긴 것부터다.
    fun findAnalyses(id: ProjectId, issueNumbers: List<Int>): List<AnalysisEntry> =
        if (issueNumbers.isEmpty()) emptyList()
        else analyses("a.issue_number in (:issues)", "", mapOf("id" to id.value, "issues" to issueNumbers))

    // 사람이 정할 것이 남은 분석. 새로 맡긴 것부터다.
    fun findUndecided(id: ProjectId, size: Int): List<AnalysisEntry> = analyses("a.id in ($UNDECIDED)", "limit :size", mapOf("id" to id.value, "size" to size))

    // 지금의 상태를 읽고, 부르는 쪽의 트랜잭션이 끝날 때까지 바뀌지 않게 한다. 함께 읽는 것은 막지 않는다.
    fun shareState(id: ProjectId): ProjectState =
        ProjectState.valueOf(checkNotNull(jdbcClient.sql("select state from project where id = ? for share").param(id.value).query(String::class.java).single()))

    private fun tasks(sql: String, params: Map<String, Any>): List<TaskId> = jdbcClient.sql(sql).params(params).query(String::class.java).list().filterNotNull().map { TaskId(it) }

    // 사람을 기다리는 분석. 오래 기다린 것부터다. workspace가 없으면(ade.mode=local) 모두 찾는다.
    fun findUndecided(workspace: WorkspaceId?, size: Int): List<UndecidedAnalysis> =
        undecided(ProjectSql.active("a", workspace), "changed_at, a.id", mapOf("workspace" to workspace?.value, "size" to size))

    private fun undecided(condition: String, order: String, params: Map<String, Any?>): List<UndecidedAnalysis> = jdbcClient.sql(
        """
        select $ENTRY, coalesce(a.finished_at, a.created_at) as changed_at, i.title
          from analysis a left join issue_title i on i.repo_key = a.repo_key and i.issue_number = a.issue_number
         where $condition and a.id in ($UNDECIDED)
         order by $order limit :size
        """,
    ).params(params)
        .query { row, _ -> UndecidedAnalysis(row.getString("project_id")?.let { ProjectId(it) }, toEntry(row), row.getString("title"), checkNotNull(row.instant("changed_at"))) }.list()

    // 새로 맡긴 차례의 index는 쓰지 않게 한다. 맞는 것이 몇 개뿐인데 모든 프로젝트의 분석을 훑는다.
    private fun analyses(condition: String, limit: String, params: Map<String, Any>): List<AnalysisEntry> = jdbcClient.sql(
        """
        select $ENTRY
          from analysis a ignore index for order by (ix_analysis_created_at)
         where a.project_id = :id and $condition
         order by a.created_at desc, a.id desc $limit
        """,
    ).params(params).query { row, _ -> toEntry(row) }.list()

    private fun toEntry(row: ResultSet): AnalysisEntry {
        val analysis = Analysis(
            id = AnalysisId(row.getString("id")),
            repo = row.getString("repo"),
            issueNumber = row.getInt("issue_number"),
            agentName = row.getString("agent_name"),
            status = AnalysisStatus.valueOf(row.getString("status")),
            cancelRequested = row.getBoolean("cancel_requested") && row.getString("status") == AnalysisStatus.RUNNING.name,
            createdAt = checkNotNull(row.instant("created_at")),
        )
        return AnalysisEntry(analysis, row.getString("summary"), row.getString("failure_reason"), row.getInt("proposals"), row.getInt("undecided"), row.getInt("unanswered"), row.answerState())
    }

    companion object {
        private const val OPEN = "select task_id from pull_request where state = 'OPEN'"
        private const val ENTRY = """a.*,
               (select count(*) from analysis_proposal p where p.analysis_id = a.id) as proposals,
               (select count(*) from analysis_proposal p where p.analysis_id = a.id and p.decision is null) as undecided,
               (select count(*) from analysis_question q where q.analysis_id = a.id and q.answer is null) as unanswered,
               ${ProjectSql.ANSWER_STATE} as answer_state"""
        private const val UNDECIDED = ProjectSql.UNDECIDED
        private val UNFINISHED: List<TaskStage> = listOf(TaskStage.WAITING, TaskStage.RUNNING, TaskStage.QUESTION, TaskStage.REVIEW)

        // 상태와 PR로 단계를 가리는 조건. TaskStage.of에서 만들어 어긋나지 않는다.
        private fun condition(stage: TaskStage): String = TaskStatus.entries.mapNotNull { status ->
            val whenOpen: Boolean = TaskStage.of(status, PullRequestState.OPEN) == stage
            val otherwise: Boolean = TaskStage.of(status, null) == stage
            when {
                whenOpen && otherwise -> "t.status = '$status'"
                whenOpen -> "(t.status = '$status' and t.id in ($OPEN))"
                otherwise -> "(t.status = '$status' and t.id not in ($OPEN))"
                else -> null
            }
        }.joinToString(" or ")
    }
}
