package com.ade.storage

import com.ade.domain.CheckProgress
import com.ade.domain.TaskId
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Repository

// Data Access 레이어. 서버가 지금 실행하는 검증(table check_progress). 작업의 시도나 설정의 확인마다 하나다. 설정의 확인의 것은 VerificationRepository가 함께 읽는다.
@Repository
class CheckProgressRepository(
    private val jdbcClient: JdbcClient,
) {
    fun save(ownerId: String, progress: CheckProgress) {
        jdbcClient.sql(
            """
            insert into check_progress (owner_id, number, total, directory, started_at) values (:owner, :number, :total, :directory, :at)
            on duplicate key update number = :number, total = :total, directory = :directory, started_at = :at
            """,
        ).param("owner", ownerId).param("number", progress.number).param("total", progress.total).param("directory", progress.directory).param("at", progress.startedAt.toDateTime()).update()
    }

    fun delete(ownerId: String) {
        jdbcClient.sql("delete from check_progress where owner_id = ?").param(ownerId).update()
    }

    fun deleteAll() {
        jdbcClient.sql("delete from check_progress").update()
    }

    // 지금 실행 중인 작업의 마지막 시도의 것만. 앞의 시도에서 지우지 못한 것이 남아 있을 수 있다.
    fun findRunning(ids: Collection<TaskId>): Map<TaskId, CheckProgress> =
        if (ids.isEmpty()) emptyMap()
        else jdbcClient.sql(
            """
            select a.task_id, p.* from check_progress p join task_attempt a on a.id = p.owner_id join task t on t.id = a.task_id
             where t.id in (:ids) and t.status = 'RUNNING'
               and not exists (select 1 from task_attempt later where later.task_id = a.task_id and later.attempt_number > a.attempt_number)
            """,
        ).param("ids", ids.map { it.value }).query { row, _ ->
            TaskId(row.getString("task_id")) to CheckProgress(row.getInt("number"), row.getInt("total"), row.getString("directory"), checkNotNull(row.instant("started_at")))
        }.list().toMap()
}
