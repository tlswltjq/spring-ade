package com.ade.storage

import com.ade.domain.AdeMode
import com.ade.domain.DefaultAgents
import com.ade.domain.TaskId
import com.ade.domain.TaskTurn
import com.ade.domain.Turn
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Repository

// Data Access 레이어. 작업마다 지금 누구 차례인지를 읽는다. 여러 작업을 모아 세는 것은 InboxRepository다.
@Repository
class TurnRepository(
    private val jdbcClient: JdbcClient,
    mode: AdeMode,
    defaults: DefaultAgents,
) {
    private val defaultAgent = TurnSql.DefaultAgent(defaults)
    private val turn: String = TurnSql.turnOf(local = mode == AdeMode.LOCAL, defaultAgent)
    private val writable: String = TurnSql.writable(local = mode == AdeMode.LOCAL)

    fun findAll(ids: List<TaskId>): Map<TaskId, TaskTurn> =
        if (ids.isEmpty()) emptyMap()
        else jdbcClient.sql(
            """
            with ${TurnSql.STUCK}
            select t.id, $turn as turn, ${TurnSql.BLOCKING} as blocking, $writable as writable from task t ${TurnSql.JOINS} where t.id in (:ids)
            """,
        ).params(defaultAgent.params).param("ids", ids.map { it.value }).query { row, _ -> TaskId(row.getString("id")) to TaskTurn(Turn.valueOf(row.getString("turn")), row.getInt("blocking"), row.getBoolean("writable")) }.list().toMap()

    // 멈춘 작업 때문에 시작하지 못하는 작업. 뒤의 뒤까지고, 목표가 정리할 것은 뺀다. TaskTurn.blocking이 세는 것과 같다.
    fun findBlockedBy(id: TaskId): List<TaskId> = jdbcClient.sql("with ${TurnSql.STUCK} select distinct id from stuck where root = :id and not in_goal order by id")
        .param("id", id.value).query(String::class.java).list().filterNotNull().map { TaskId(it) }
}
