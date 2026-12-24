package com.ade.storage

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
) {
    fun readQueue(kind: RunKind, now: Instant): QueueState {
        // 작업은 다시 기다리게 될 수 있다. 상태를 바꾼 때부터 센다.
        val (queue: String, waitingSince: String, runs: String) = when (kind) {
            RunKind.TASK -> Triple("task", "updated_at", "task_attempt")
            RunKind.ANALYSIS -> Triple("analysis", "created_at", "analysis")
        }
        return jdbcClient.sql(
            """
            select (select count(*) from $queue where status = 'QUEUED') as waiting,
                   (select min($waitingSince) from $queue where status = 'QUEUED') as waiting_since,
                   (select count(*) from $queue where status = 'RUNNING') as running,
                   (select count(*) from $runs where status = 'INTERRUPTED') as interrupted
            """,
        ).query { row, _ ->
            val longestWait: Duration = row.instant("waiting_since")?.let { Duration.between(it, now) } ?: Duration.ZERO
            QueueState(row.getInt("waiting"), maxOf(longestWait, Duration.ZERO), row.getInt("running"), row.getLong("interrupted"))
        }.single()
    }

    fun countPushed(): Int = jdbcClient.sql("select count(*) from task where status = 'PUSHED'").query(Int::class.java).single()
}
