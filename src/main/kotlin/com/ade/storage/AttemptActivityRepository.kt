package com.ade.storage

import com.ade.domain.ActionKind
import com.ade.domain.AttemptActivity
import com.ade.domain.AttemptId
import com.ade.domain.TaskId
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Repository

// Data Access 레이어. agent가 마지막으로 한 일(table attempt_activity). 시도마다 하나다.
@Repository
class AttemptActivityRepository(
    private val jdbcClient: JdbcClient,
) {
    // task_attempt는 읽지도 잠그지도 않는다. 시도가 끝났는지는 읽을 때 본다.
    fun save(id: AttemptId, activity: AttemptActivity) {
        jdbcClient.sql(
            """
            insert into attempt_activity (attempt_id, kind, target, action_count, acted_at) values (:id, :kind, :target, :count, :at)
            on duplicate key update kind = :kind, target = :target, action_count = :count, acted_at = :at
            """,
        ).param("id", id.value).param("kind", activity.kind.name).param("target", activity.target).param("count", activity.count).param("at", activity.at.toDateTime()).update()
    }

    // 지금 실행 중인 시도의 것만.
    fun findRunning(ids: Collection<TaskId>): Map<TaskId, AttemptActivity> =
        if (ids.isEmpty()) emptyMap()
        else jdbcClient.sql(
            """
            select a.task_id, v.* from task_attempt a join attempt_activity v on v.attempt_id = a.id
             where a.task_id in (:ids) and a.status = 'RUNNING'
            """,
        ).param("ids", ids.map { it.value }).query { row, _ ->
            TaskId(row.getString("task_id")) to AttemptActivity(ActionKind.valueOf(row.getString("kind")), row.getString("target"), row.getInt("action_count"), checkNotNull(row.instant("acted_at")))
        }.list().toMap()
}
