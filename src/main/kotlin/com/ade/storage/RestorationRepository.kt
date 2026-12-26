package com.ade.storage

import com.ade.domain.TaskId
import java.time.Instant
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Repository

// Data Access 레이어. DB를 백업에서 되살린 기록(restoration)과, 되살린 뒤 아직 확인하지 않은 작업(restored_task)을 읽고 쓴다.
@Repository
class RestorationRepository(
    private val jdbcClient: JdbcClient,
) {
    // 마지막으로 되살린 때. 되살린 적이 없으면 null이다.
    fun findLast(): Instant? = jdbcClient.sql("select max(restored_at) as restored_at from restoration").query { row, _ -> listOfNotNull(row.instant("restored_at")) }.single().firstOrNull()

    fun isSettled(): Boolean = jdbcClient.sql("select count(*) from restoration where settled_at is null").query(Int::class.java).single() == 0

    fun markSettled(settledAt: Instant) {
        jdbcClient.sql("update restoration set settled_at = ? where settled_at is null").param(settledAt.toDateTime()).update()
    }

    // 이미 있으면 그대로 둔다. 확인하기 전에 만든 백업을 다시 되살렸을 수 있다.
    fun appendUnconfirmed(id: TaskId) {
        if (!isUnconfirmed(id)) jdbcClient.sql("insert into restored_task (task_id) values (?)").param(id.value).update()
    }

    fun findUnconfirmed(): List<TaskId> = jdbcClient.sql("select task_id from restored_task order by task_id").query(String::class.java).list().filterNotNull().map { TaskId(it) }

    fun isUnconfirmed(id: TaskId): Boolean = jdbcClient.sql("select count(*) from restored_task where task_id = ?").param(id.value).query(Int::class.java).single() > 0

    fun removeUnconfirmed(id: TaskId) {
        jdbcClient.sql("delete from restored_task where task_id = ?").param(id.value).update()
    }
}
