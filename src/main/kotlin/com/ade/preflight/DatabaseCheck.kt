package com.ade.preflight

import com.ade.AdeConfiguration
import com.ade.domain.AdeMode
import com.ade.domain.AgentExecutor
import com.ade.domain.AgentProfile
import com.ade.domain.AgentResources
import com.ade.domain.AgentWork
import com.ade.domain.ModelPrices
import com.ade.domain.StarterAgents
import java.sql.Connection
import java.sql.DriverManager
import java.sql.SQLException
import java.util.Properties
import tools.jackson.databind.json.JsonMapper

// 서버와 같은 접속 정보로 DB에 접속해 본다. 읽기만 한다.
class DatabaseCheck(
    private val settings: Settings,
) {
    fun run(): List<Finding> {
        val environment = settings.environment
        val url: String = environment.getProperty("spring.datasource.url")?.ifBlank { null }
            ?: return listOf(fail("DB의 주소가 없습니다.", "ade-local.example.yml의 spring.datasource를 ade-local.yml에 옮겨 적습니다."))
        val login = Properties().apply {
            environment.getProperty("spring.datasource.username")?.let { setProperty("user", it) }
            environment.getProperty("spring.datasource.password")?.let { setProperty("password", it) }
            setProperty("connectTimeout", "5000")
            setProperty("socketTimeout", "10000")
        }
        return try {
            DriverManager.getConnection(url, login).use { inspect(it) }
        } catch (e: SQLException) {
            listOf(unreachable(e))
        }
    }

    private fun unreachable(e: SQLException): Finding = when (e.sqlState?.take(2)) {
        "28" -> fail("DB가 로그인을 거절했습니다.", "ade-local.yml의 spring.datasource.username과 password를 확인합니다.")
        "42" -> fail("DB에 접속했지만 그 이름의 database를 쓸 수 없습니다.", "ade-local.yml의 spring.datasource.url 끝에 적은 이름을 확인합니다.")
        "08" -> fail("DB에 연결되지 않습니다.", "docker compose -f docker/compose.yml up -d --wait를 실행하고, 주소와 port가 맞는지 확인합니다.")
        else -> fail("DB에 접속하지 못했습니다: ${e.message}", "ade-local.yml의 spring.datasource를 확인합니다.")
    }

    private fun inspect(connection: Connection): List<Finding> {
        val version: String = connection.metaData.databaseProductVersion
        return listOf(
            if (version.startsWith("8.4.")) ok("MySQL $version") else warn("MySQL 8.4가 아닙니다: $version. 다른 버전에서는 확인하지 않았습니다.", "docker/compose.yml의 MySQL을 씁니다."),
        ) + listOfNotNull(failedMigration(connection)) + defaultAgents(connection) + listOfNotNull(defaultAnalyst(connection))
    }

    // 서버가 뜨면서 table을 고치다 실패하면 Flyway가 적어 두고, 사람이 고칠 때까지 다시 뜨지 않는다.
    private fun failedMigration(connection: Connection): Finding? {
        val version: String = try {
            connection.createStatement().use { statement ->
                statement.executeQuery("select version from flyway_schema_history where success = false").use { if (it.next()) it.getString(1) else return null }
            }
        } catch (e: SQLException) {
            // 서버를 아직 한 번도 켜지 않아 table이 없다.
            return null
        }
        return fail(
            "DB의 table을 고치다 실패한 적이 있어 서버가 뜨지 않습니다: V$version",
            "src/main/resources/db/migration의 V${version}이 바꾼 것 가운데 DB에 남은 것을 되돌리고, table flyway_schema_history에서 그 version의 행을 지웁니다.",
        )
    }

    // 서버가 없는 기본 에이전트를 등록한다(DefaultAgentRegistrar). 자원이 하나도 없는 것은 SettingsCheck가 알린다.
    private val registersItself: Boolean = settings.properties.mode == AdeMode.APP

    // 저장소마다 적은 것까지 하나씩 본다.
    private fun defaultAgents(connection: Connection): List<Finding> =
        AdeConfiguration().defaultAgents(settings.properties).repositoriesByTaskAgent.keys.filterNotNull().map { name ->
            val agent: FoundAgent? = find(connection, name)
            when (agent?.executor?.work) {
                AgentWork.TASK ->
                    if (agent.executor.canChangeCode(agent.tools)) ok("기본 에이전트가 등록되어 있습니다: $name")
                    else warn("기본 에이전트에 코드를 고칠 도구가 없습니다: $name. 작업이 접수되지 않습니다.", "에이전트의 allowedTools에 Edit과 Write를 더하거나, ade.default-agent에 다른 에이전트를 적습니다.")
                AgentWork.ANALYSIS -> warn("기본 에이전트가 이슈 분석을 맡는 것입니다: $name. 작업이 접수되지 않습니다.", "ade.default-agent에 실행기가 SPRING_AI가 아닌 에이전트를 적습니다.")
                null -> if (registersItself) starter("기본 에이전트", name, StarterAgents::forTask) else warn("기본 에이전트가 아직 등록되지 않았습니다: $name. 등록할 때까지 작업이 접수되지 않습니다.", REGISTER)
            }
        }

    private fun defaultAnalyst(connection: Connection): Finding? {
        val name: String = AdeConfiguration().defaultAgents(settings.properties).analysis ?: return null
        return when (find(connection, name)?.executor?.work) {
            AgentWork.ANALYSIS -> ok("분석을 맡을 에이전트가 등록되어 있습니다: $name")
            AgentWork.TASK -> warn("분석을 맡을 에이전트가 작업을 맡는 것입니다: $name. 이슈의 댓글로 분석할 수 없습니다.", "ade.default-analyst에 실행기가 SPRING_AI인 에이전트를 적습니다.")
            null -> if (registersItself) starter("분석을 맡을 에이전트", name, StarterAgents::forAnalysis) else warn("분석을 맡을 에이전트가 아직 등록되지 않았습니다: $name. 등록할 때까지 이슈의 댓글로 분석할 수 없습니다.", REGISTER)
        }
    }

    // 서버를 켤 때 등록할 것. 맞는 자원과 가격이 있는지 등록할 때(AgentRegistrar)와 같게 본다.
    private fun starter(label: String, name: String, choicesFor: (String) -> List<AgentProfile>): Finding {
        val canRegister: Boolean = try {
            val resources: AgentResources = AdeConfiguration().agentResources(settings.properties)
            val prices: ModelPrices = AdeConfiguration().modelPrices(settings.properties)
            choicesFor(name).any { agent -> (!agent.executor.pricedByServer || prices.find(agent.model) != null) && resources.all.any { it.type in agent.executor.resourceTypes && it.affords(agent) } }
        } catch (e: IllegalArgumentException) {
            // 이름이나 자원의 설정이 틀렸다.
            false
        }
        return if (canRegister) ok("$label: 서버를 켤 때 등록합니다: $name")
        else warn("$label: 서버가 등록할 수 없습니다: $name. 등록할 때까지 그 일을 맡지 않습니다.", "맞는 자원이 있는지, budget-usd가 상한(작업 5달러, 분석 1달러)의 1.2배보다 큰지 확인합니다. 아니면 상한을 낮춘 에이전트를 화면에서 등록합니다.")
    }

    private class FoundAgent(val executor: AgentExecutor, val tools: List<String>)

    // 그 에이전트의 마지막 버전. 등록되어 있지 않으면 null이다.
    private fun find(connection: Connection, name: String): FoundAgent? = try {
        connection.prepareStatement("select executor, allowed_tools from agent_version where agent_name = ? order by version desc limit 1").use { statement ->
            statement.setString(1, name)
            statement.executeQuery().use { if (it.next()) FoundAgent(AgentExecutor.valueOf(it.getString(1)), JsonMapper().readValue(it.getString(2), Array<String>::class.java).toList()) else null }
        }
    } catch (e: SQLException) {
        // 서버를 아직 한 번도 켜지 않아 table이 없다.
        null
    }

    companion object {
        private const val REGISTER = "서버를 켠 뒤 README의 \"에이전트\"를 따라 등록합니다."
    }
}
