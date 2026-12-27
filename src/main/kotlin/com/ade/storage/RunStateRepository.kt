package com.ade.storage

import com.ade.domain.AdeMode
import com.ade.domain.QueueState
import com.ade.domain.RunKind
import java.time.Duration
import java.time.Instant
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Repository

// Data Access 레이어. 기다리거나 실행 중이거나 끊긴 것을 센다.
@Repository
class RunStateRepository(
    private val jdbcClient: JdbcClient,
    private val mode: AdeMode,
) {
    fun readQueue(kind: RunKind, now: Instant): QueueState {
        val (queue: String, runs: String) = when (kind) {
            RunKind.TASK -> "task" to "task_attempt"
            RunKind.ANALYSIS -> "analysis" to "analysis"
        }
        val waiting: String = when (kind) {
            RunKind.TASK -> "select count(*) as size, min(${TaskSql.READY_SINCE}) as since from ${TaskSql.WAITING} and ${TaskSql.READY}"
            RunKind.ANALYSIS -> "select count(*) as size, min(created_at) as since from analysis a where ${AnalysisRepository.READY}"
        }
        return jdbcClient.sql(
            """
            select waiting.size as waiting, waiting.since as waiting_since,
                   (select count(*) from $queue where status = 'RUNNING') as running,
                   (select count(*) from $runs where status = 'INTERRUPTED') as interrupted
              from ($waiting) waiting
            """,
        ).param("local", mode == AdeMode.LOCAL).query { row, _ ->
            val longestWait: Duration = row.instant("waiting_since")?.let { Duration.between(it, now) } ?: Duration.ZERO
            QueueState(row.getInt("waiting"), maxOf(longestWait, Duration.ZERO), row.getInt("running"), row.getLong("interrupted"))
        }.single()
    }

    // 먼저 끝나야 할 작업을 기다리는 작업의 수.
    fun countBlocked(): Int = jdbcClient.sql("select count(*) from ${TaskSql.WAITING} and not ${TaskSql.PRIOR_ENDED}").query(Int::class.java).single()

    fun countPushed(): Int = jdbcClient.sql("select count(*) from task where status = 'PUSHED'").query(Int::class.java).single()
}
