package com.ade.storage

import com.ade.domain.PullRequestState
import com.ade.domain.StageCount
import com.ade.domain.TaskFilter
import com.ade.domain.TaskId
import com.ade.domain.TaskStage
import com.ade.domain.TaskStatus
import com.ade.domain.WorkspaceId
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Repository

// Data Access 레이어. 작업을 사람이 볼 단계(TaskStage)로 세고 찾는다.
// 끝난 작업이 많이 쌓인다. 작업마다 PR을 찾지 않고, 몇 개뿐인 열린 PR에서 거꾸로 찾는다.
@Repository
class TaskBoardRepository(
    private val jdbcClient: JdbcClient,
) {
    // workspaceId가 있으면 그 작업 공간의 것만 센다. 저장소의 이름은 접수할 때의 것이 아니라 지금의 것이다.
    fun count(workspaceId: WorkspaceId?): List<StageCount> = if (workspaceId == null) countAll() else countOf(workspaceId)

    private fun countAll(): List<StageCount> {
        val reviews: Map<String, Int> = jdbcClient.sql(
            "select t.repo, count(*) as size from pull_request p join task t on t.id = p.task_id where p.state = 'OPEN' and t.status = 'PR_OPENED' group by t.repo",
        ).query { row, _ -> row.getString("repo") to row.getInt("size") }.list().toMap()
        val sizes: List<Triple<String, TaskStatus, Int>> = jdbcClient.sql("select repo, status, count(*) as size from task group by repo, status")
            .query { row, _ -> Triple(row.getString("repo"), TaskStatus.valueOf(row.getString("status")), row.getInt("size")) }.list()
        return toCounts(sizes, reviews)
    }

    private fun countOf(workspaceId: WorkspaceId): List<StageCount> {
        val reviews: Map<String, Int> = jdbcClient.sql(
            "select $NAME as name, count(*) as size from pull_request p join task t on t.id = p.task_id $REPOSITORY " +
                "where p.state = 'OPEN' and t.status = 'PR_OPENED' and ${ProjectSql.visible("t", workspaceId)} group by name",
        ).param("workspace", workspaceId.value).query { row, _ -> row.getString("name") to row.getInt("size") }.list().toMap()
        val sizes: List<Triple<String, TaskStatus, Int>> = jdbcClient.sql(
            "select $NAME as name, t.status, count(*) as size from task t $REPOSITORY where ${ProjectSql.visible("t", workspaceId)} group by name, t.status",
        ).param("workspace", workspaceId.value)
            .query { row, _ -> Triple(row.getString("name"), TaskStatus.valueOf(row.getString("status")), row.getInt("size")) }.list()
        return toCounts(sizes, reviews)
    }

    private fun toCounts(sizes: List<Triple<String, TaskStatus, Int>>, reviews: Map<String, Int>): List<StageCount> =
        sizes.flatMap { (repo, status, size) ->
            val open: Int = if (status == TaskStatus.PR_OPENED) reviews[repo] ?: 0 else 0
            listOf(StageCount(repo, TaskStage.of(status, PullRequestState.OPEN), open), StageCount(repo, TaskStage.of(status, null), size - open))
        }.groupBy { it.repo to it.stage }
        .map { (key, counts) -> StageCount(key.first, key.second, counts.sumOf { it.count }) }
        .filter { it.count > 0 }

    // 마지막으로 바뀐 것부터 한 쪽만 찾는다.
    fun find(workspaceId: WorkspaceId?, filter: TaskFilter, pageSize: Int): List<TaskId> = jdbcClient.sql(
        "select t.id from task t ${if (workspaceId == null) "" else REPOSITORY} where (:repo is null or ${if (workspaceId == null) "t.repo" else NAME} = :repo) " +
            "and ${ProjectSql.visible("t", workspaceId)} " +
            "and (${filter.stage?.let { condition(it) } ?: "true"}) order by t.updated_at desc, t.id desc limit :size offset :offset",
    ).param("repo", filter.repo).param("workspace", workspaceId?.value).param("size", pageSize).param("offset", filter.page.toLong() * pageSize)
        .query(String::class.java).list().filterNotNull().map { TaskId(it) }

    // 그 가운데 먼저 끝나야 할 작업을 기다리는 것.
    fun findBlocked(ids: List<TaskId>): Set<TaskId> {
        if (ids.isEmpty()) return emptySet()
        return jdbcClient.sql("select t.id from ${TaskSql.WAITING} and not ${TaskSql.PRIOR_ENDED} and t.id in (:ids)").param("ids", ids.map { it.value })
            .query(String::class.java).list().filterNotNull().map { TaskId(it) }.toSet()
    }

    // 상태와 PR로 단계를 가리는 조건. TaskStage.of와 같아야 한다.
    private fun condition(stage: TaskStage): String = when (stage) {
        TaskStage.WAITING -> "t.status = 'QUEUED'"
        TaskStage.RUNNING -> "t.status in ('RUNNING', 'PUSHED')"
        TaskStage.QUESTION -> "t.status = 'ASKED'"
        TaskStage.REVIEW -> "t.status = 'PR_OPENED' and t.id in ($OPEN)"
        TaskStage.FAILED -> "t.status = 'FAILED'"
        TaskStage.ENDED -> "t.status in ('NO_CHANGES', 'CANCELED') or (t.status = 'PR_OPENED' and t.id not in ($OPEN))"
    }

    companion object {
        private const val REPOSITORY = "left join project owner on owner.id = t.project_id left join github_repository named on named.id = owner.repository_id"

        // 저장소의 지금 이름. 옮기지 않은 기록은 접수할 때의 이름이다.
        private const val NAME = "coalesce(named.full_name, t.repo)"

        private const val OPEN = "select task_id from pull_request where state = 'OPEN'"
    }
}
