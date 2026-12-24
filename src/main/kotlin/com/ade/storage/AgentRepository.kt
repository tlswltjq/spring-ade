package com.ade.storage

import com.ade.domain.AgentExecutor
import com.ade.domain.AgentProfile
import com.ade.domain.RegisteredAgent
import com.ade.domain.ResourceSelection
import com.ade.domain.SelectionMode
import java.sql.ResultSet
import java.time.Duration
import java.time.Instant
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Repository
import tools.jackson.databind.json.JsonMapper

// Data Access 레이어. 등록한 에이전트의 저장소다. table agent와 agent_version을 읽고 쓴다.
@Repository
class AgentRepository(
    private val jdbcClient: JdbcClient,
    private val json: JsonMapper,
) {
    // 이름의 행을 만들거나 찾아, 부르는 쪽의 트랜잭션이 끝날 때까지 잠근다.
    fun lock(name: String, createdAt: Instant) {
        jdbcClient.sql("insert into agent (name, created_at) values (?, ?) on duplicate key update name = agent.name")
            .params(name, createdAt.toDateTime()).update()
    }

    fun append(agent: RegisteredAgent) {
        val profile: AgentProfile = agent.profile
        jdbcClient.sql(
            """
            insert into agent_version (agent_name, version, executor, model, role, allowed_tools, selection, resources, fallback, time_limit_seconds, budget_usd, created_at)
            values (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            """,
        ).params(
            listOf(
                profile.name, agent.version, profile.executor.name, profile.model, profile.role, json.writeValueAsString(profile.allowedTools),
                profile.selection.mode.name, json.writeValueAsString(profile.selection.resources), profile.fallback, profile.timeLimit.toSeconds(),
                profile.budgetUsd, agent.registeredAt.toDateTime(),
            ),
        ).update()
    }

    fun findLatest(name: String): RegisteredAgent? =
        jdbcClient.sql("select * from agent_version where agent_name = ? order by version desc limit 1").param(name)
            .query { row, _ -> toAgent(row) }.optional().orElse(null)

    fun findVersions(name: String): List<RegisteredAgent> =
        jdbcClient.sql("select * from agent_version where agent_name = ? order by version desc").param(name).query { row, _ -> toAgent(row) }.list()

    fun findAllLatest(): List<RegisteredAgent> = jdbcClient.sql(
        """
        select v.* from agent_version v
          join (select agent_name, max(version) as version from agent_version group by agent_name) latest using (agent_name, version)
         order by v.agent_name
        """,
    ).query { row, _ -> toAgent(row) }.list()

    private fun toAgent(row: ResultSet) = RegisteredAgent(
        version = row.getInt("version"),
        profile = AgentProfile(
            name = row.getString("agent_name"),
            executor = AgentExecutor.valueOf(row.getString("executor")),
            model = row.getString("model"),
            role = row.getString("role"),
            allowedTools = row.strings("allowed_tools"),
            selection = ResourceSelection(SelectionMode.valueOf(row.getString("selection")), row.strings("resources")),
            timeLimit = Duration.ofSeconds(row.getLong("time_limit_seconds")),
            budgetUsd = row.getBigDecimal("budget_usd"),
            fallback = row.getString("fallback"),
        ),
        registeredAt = checkNotNull(row.instant("created_at")),
    )

    private fun ResultSet.strings(column: String): List<String> = json.readValue(getString(column), Array<String>::class.java).toList()
}
