package com.ade.storage

import com.ade.domain.PullRequestState
import com.ade.domain.StageCount
import com.ade.domain.TaskFilter
import com.ade.domain.TaskId
import com.ade.domain.TaskStage
import com.ade.domain.TaskStatus
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Repository

// Data Access 레이어. 작업을 사람이 볼 단계(TaskStage)로 세고 찾는다.
// 끝난 작업이 많이 쌓인다. 작업마다 PR을 찾지 않고, 몇 개뿐인 열린 PR에서 거꾸로 찾는다.
@Repository
class TaskBoardRepository(
    private val jdbcClient: JdbcClient,
) {
    fun count(): List<StageCount> {
        val reviews: Map<String, Int> = jdbcClient.sql(
            "select t.repo, count(*) as size from pull_request p join task t on t.id = p.task_id where p.state = 'OPEN' and t.status = 'PR_OPENED' group by t.repo",
        ).query { row, _ -> row.getString("repo") to row.getInt("size") }.list().toMap()
        return jdbcClient.sql("select repo, status, count(*) as size from task group by repo, status")
            .query { row, _ -> Triple(row.getString("repo"), TaskStatus.valueOf(row.getString("status")), row.getInt("size")) }.list()
            .flatMap { (repo, status, size) ->
                val open: Int = if (status == TaskStatus.PR_OPENED) reviews[repo] ?: 0 else 0
                listOf(StageCount(repo, TaskStage.of(status, PullRequestState.OPEN), open), StageCount(repo, TaskStage.of(status, null), size - open))
            }
            .groupBy { it.repo to it.stage }
            .map { (key, counts) -> StageCount(key.first, key.second, counts.sumOf { it.count }) }
            .filter { it.count > 0 }
    }

    // 마지막으로 바뀐 것부터 한 쪽만 찾는다.
    fun find(filter: TaskFilter, pageSize: Int): List<TaskId> = jdbcClient.sql(
        "select t.id from task t where (:repo is null or t.repo = :repo) and (${filter.stage?.let { condition(it) } ?: "true"}) order by t.updated_at desc, t.id desc limit :size offset :offset",
    ).param("repo", filter.repo).param("size", pageSize).param("offset", filter.page.toLong() * pageSize).query(String::class.java).list().filterNotNull().map { TaskId(it) }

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
        TaskStage.REVIEW -> "t.status = 'PR_OPENED' and t.id in ($OPEN)"
        TaskStage.FAILED -> "t.status = 'FAILED'"
        TaskStage.ENDED -> "t.status in ('NO_CHANGES', 'CANCELED') or (t.status = 'PR_OPENED' and t.id not in ($OPEN))"
    }

    companion object {
        private const val OPEN = "select task_id from pull_request where state = 'OPEN'"
    }
}
