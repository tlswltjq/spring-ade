package com.ade.storage

import com.ade.domain.GateEntry
import com.ade.domain.GateRecord
import com.ade.domain.TaskId
import java.time.Instant
import java.util.UUID
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Repository
import tools.jackson.databind.json.JsonMapper

@Repository
class ReviewGateRepository(private val jdbc: JdbcClient, private val json: JsonMapper) {
    fun latest(task: TaskId): GateEntry? = jdbc.sql("select * from review_gate where task_id = ? order by seq desc limit 1")
        .param(task.value).query { row, _ ->
            GateEntry(row.getString("token"), json.readValue(row.getString("snapshot"), GateRecord::class.java), row.getBoolean("published"), row.getString("error"))
        }.optional().orElse(null)

    fun append(task: TaskId, record: GateRecord, now: Instant): GateEntry {
        val token = UUID.randomUUID().toString()
        jdbc.sql("insert into review_gate(task_id, token, snapshot, created_at) values (?, ?, ?, ?)")
            .params(task.value, token, json.writeValueAsString(record), now.toDateTime()).update()
        return GateEntry(token, record, false, null)
    }

    fun mark(token: String, error: String?) {
        jdbc.sql("update review_gate set published = ?, error = nullif(?, '') where token = ?")
            .params(error == null, error.orEmpty(), token).update()
    }
}
