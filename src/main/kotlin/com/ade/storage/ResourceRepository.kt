package com.ade.storage

import com.ade.domain.LastLimit
import com.ade.domain.LastQuota
import com.ade.domain.QuotaUsage
import com.ade.domain.ResourceUsage
import java.time.Instant
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Repository

// Data Access 레이어. 자원의 이름은 table resource에 있고, 쓴 양은 시도(task_attempt)와 분석(analysis), 이슈 분류(issue_triage)에서 계산한다.
@Repository
class ResourceRepository(
    private val jdbcClient: JdbcClient,
) {
    // 이미 있으면 그대로 둔다.
    fun register(name: String, createdAt: Instant) {
        jdbcClient.sql("insert into resource (name, created_at) values (?, ?) on duplicate key update name = resource.name")
            .params(name, createdAt.toDateTime()).update()
    }

    // 트랜잭션이 끝날 때까지 그 자원의 행을 잠근다.
    fun lock(name: String) {
        check(jdbcClient.sql("select name from resource where name = ? for update").param(name).query(String::class.java).optional().isPresent) {
            "등록하지 않은 자원입니다: $name"
        }
    }

    fun recordTriageLimit(name: String, until: Instant) {
        jdbcClient.sql("update resource set triage_limit_until = :until where name = :name and (triage_limit_until is null or triage_limit_until < :until)")
            .param("name", name).param("until", until.toDateTime()).update()
    }

    fun findTriageLimit(name: String, now: Instant): Instant? =
        jdbcClient.sql("select triage_limit_until from resource where name = ? and triage_limit_until > ?")
            .params(name, now.toDateTime()).query { row, _ -> checkNotNull(row.instant("triage_limit_until")) }.optional().orElse(null)

    // 끝난 시도는 계속 쌓이므로 실행 중인 것과 쓴 금액이 있는 것만 읽는다. 구독으로 실행한 시도에는 쓴 금액이 없다.
    // index를 MySQL이 고르게 두면 ix_task_attempt_resource를 골라 그 자원의 시도를 모두 읽을 때가 있다(끝난 시도 20,000개에서 확인).
    // 이슈 분류는 짧은 글 한 번이라 작업과 함께 실행한다. 동시에 실행하는 수에는 넣지 않고 금액만 센다.
    fun readUsage(name: String): ResourceUsage = jdbcClient.sql(
        """
        select sum(running) as running, coalesce(sum(reserved_usd), 0) as reserved_usd, coalesce(sum(charged_usd), 0) as charged_usd
          from (select count(*) as running, sum(reserved_usd) as reserved_usd, null as charged_usd from task_attempt where resource_name = :name and status = 'RUNNING'
                union all
                select 0, null, sum(charged_usd) from task_attempt force index (ix_task_attempt_charged) where resource_name = :name and charged_usd is not null
                union all
                select count(*), sum(reserved_usd), null from analysis where resource_name = :name and status = 'RUNNING'
                union all
                select 0, null, sum(charged_usd) from analysis force index (ix_analysis_charged) where resource_name = :name and charged_usd is not null
                union all
                select 0, sum(reserved_usd), null from issue_triage where resource_name = :name and status = 'RUNNING'
                union all
                select 0, null, sum(charged_usd) from issue_triage force index (ix_issue_triage_charged) where resource_name = :name and charged_usd is not null) used
        """,
    ).param("name", name).query { row, _ -> ResourceUsage(row.getInt("running"), row.getBigDecimal("reserved_usd"), row.getBigDecimal("charged_usd")) }.single()

    // 한도의 종류마다 가장 나중에 끝난 시도에서 읽은 값. group by에 자원의 이름이 있어야 MySQL이 index에서 종류마다 마지막 하나만 읽는다.
    fun findLastQuotas(name: String): List<LastQuota> = jdbcClient.sql(
        """
        select * from (
            select q.*, row_number() over (partition by quota_window order by attempt_id) as recency
              from task_attempt_quota q
              join (select resource_name, quota_window, max(finished_at) as finished_at from task_attempt_quota where resource_name = :name group by resource_name, quota_window) last
                using (resource_name, quota_window, finished_at)
        ) read_quota where recency = 1 order by quota_window
        """,
    ).param("name", name).query { row, _ ->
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

    // 사용 한도에 걸린 마지막 시도. 거절됐다고 온 한도의 초기화 시각을 쓰고, 그런 것이 없으면 다 쓴 한도의 것을 쓴다.
    fun findLastLimit(name: String): LastLimit? = jdbcClient.sql(
        """
        select a.finished_at,
               coalesce(max(if(q.status = 'rejected', q.resets_at, null)), max(if(q.last_utilization >= 1, q.resets_at, null))) as resets_at
          from task_attempt a left join task_attempt_quota q on q.attempt_id = a.id
         where a.resource_name = ? and a.status = 'LIMIT_EXCEEDED'
         group by a.id, a.finished_at order by a.finished_at desc, a.id limit 1
        """,
    ).param(name).query { row, _ -> LastLimit(checkNotNull(row.instant("finished_at")), row.instant("resets_at")) }.optional().orElse(null)
}
