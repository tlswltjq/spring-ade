package com.ade.storage

import com.ade.domain.LastQuota
import com.ade.domain.QuotaUsage
import com.ade.domain.ResourceUsage
import java.sql.ResultSet
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneOffset
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Repository

// Data Access 레이어. 자원의 이름은 table resource에 있고, 쓴 양은 시도(task_attempt)에서 계산한다.
@Repository
class ResourceRepository(
    private val jdbcClient: JdbcClient,
) {
    // 이미 있으면 그대로 둔다.
    fun register(name: String, createdAt: Instant) {
        jdbcClient.sql("insert into resource (name, created_at) values (?, ?) on duplicate key update name = resource.name")
            .params(name, LocalDateTime.ofInstant(createdAt, ZoneOffset.UTC)).update()
    }

    // 트랜잭션이 끝날 때까지 그 자원의 행을 잠근다.
    fun lock(name: String) {
        check(jdbcClient.sql("select name from resource where name = ? for update").param(name).query(String::class.java).optional().isPresent) {
            "등록하지 않은 자원입니다: $name"
        }
    }

    fun readUsage(name: String): ResourceUsage = jdbcClient.sql(
        """
        select coalesce(sum(status = 'RUNNING'), 0) as running,
               coalesce(sum(if(status = 'RUNNING', reserved_usd, 0)), 0) as reserved_usd,
               coalesce(sum(charged_usd), 0) as charged_usd
          from task_attempt where resource_name = ?
        """,
    ).param(name).query { row, _ -> ResourceUsage(row.getInt("running"), row.getBigDecimal("reserved_usd"), row.getBigDecimal("charged_usd")) }.single()

    // 한도의 종류마다 가장 나중에 끝난 시도에서 읽은 값.
    fun findLastQuotas(name: String): List<LastQuota> = jdbcClient.sql(
        """
        select * from (
            select q.*, a.finished_at, row_number() over (partition by q.quota_window order by a.finished_at desc, a.id) as recency
              from task_attempt_quota q join task_attempt a on a.id = q.attempt_id
             where a.resource_name = ? and a.finished_at is not null
        ) read_quota where recency = 1 order by quota_window
        """,
    ).param(name).query { row, _ ->
        LastQuota(
            QuotaUsage(
                window = row.getString("quota_window"),
                firstUtilization = row.getBigDecimal("first_utilization"),
                lastUtilization = row.getBigDecimal("last_utilization"),
                status = row.getString("status"),
                resetsAt = row.instant("resets_at"),
            ),
            readAt = checkNotNull(row.instant("finished_at")),
        )
    }.list()

    private fun ResultSet.instant(column: String): Instant? = getObject(column, LocalDateTime::class.java)?.toInstant(ZoneOffset.UTC)
}
