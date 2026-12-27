package com.ade.preflight

import com.ade.AdeProperties
import com.ade.domain.AdeMode
import com.ade.domain.ResourceType
import java.math.BigDecimal
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.springframework.mock.env.MockEnvironment
import org.testcontainers.mysql.MySQLContainer

@Tag("db")
class DatabaseCheckTest {
    @Test
    @DisplayName("접속되지 않는 이유를 구분하고, 기본 에이전트를 등록했는지 본다")
    fun checksDatabase() {
        assertEquals(listOf("FAIL DB의 주소가 없습니다."), check(null, null, null))
        assertEquals(listOf("FAIL DB에 연결되지 않습니다."), check("jdbc:mysql://127.0.0.1:1/ade", "ade", "ade"))

        MySQLContainer("mysql:8.4").use { mysql ->
            mysql.start()
            fun check(password: String = mysql.password, url: String = mysql.jdbcUrl) = check(url, mysql.username, password)

            assertEquals(
                listOf(
                    "WARN 기본 에이전트가 아직 등록되지 않았습니다: kotlin-backend. 등록할 때까지 작업이 접수되지 않습니다.",
                    "WARN 분석을 맡을 에이전트가 아직 등록되지 않았습니다: issue-analyst. 등록할 때까지 이슈의 댓글로 분석할 수 없습니다.",
                ),
                check().takeLast(2),
            )
            fun withKey(budget: String) = AdeProperties(
                mode = AdeMode.APP, resources = listOf(AdeProperties.Resource("key", ResourceType.ANTHROPIC_API_KEY, "secret", budgetUsd = BigDecimal(budget))),
                modelPrices = mapOf("claude-sonnet-5-6" to AdeProperties.Price(BigDecimal.ONE, BigDecimal.ONE, BigDecimal.ONE, BigDecimal.ONE)),
            )
            assertEquals(
                listOf("OK 기본 에이전트: 서버를 켤 때 등록합니다: basic", "OK 분석을 맡을 에이전트: 서버를 켤 때 등록합니다: basic-analyst"),
                check(mysql.jdbcUrl, mysql.username, mysql.password, withKey("6")).takeLast(2),
            )
            // 상한이 5달러면 6달러를 잡는다.
            assertEquals(
                listOf("WARN 기본 에이전트: 서버가 등록할 수 없습니다: basic. 등록할 때까지 그 일을 맡지 않습니다.", "OK 분석을 맡을 에이전트: 서버를 켤 때 등록합니다: basic-analyst"),
                check(mysql.jdbcUrl, mysql.username, mysql.password, withKey("5")).takeLast(2),
            )
            assertEquals(listOf("FAIL DB가 로그인을 거절했습니다."), check(password = "wrong"))
            assertEquals(listOf("FAIL DB에 접속했지만 그 이름의 database를 쓸 수 없습니다."), check(url = mysql.jdbcUrl.replace(mysql.databaseName, "other")))

            mysql.createConnection("").use { connection ->
                connection.createStatement().use {
                    it.execute("create table agent_version (agent_name varchar(50) not null, executor varchar(30) not null, version int not null, allowed_tools json not null)")
                    it.execute("insert into agent_version values ('kotlin-backend', 'CLAUDE_CLI', 1, '[\"Read\"]'), ('kotlin-backend', 'CLAUDE_CLI', 2, '[\"Edit\"]'), ('issue-analyst', 'SPRING_AI', 1, '[\"read_file\"]'), ('reviewer', 'CLAUDE_CLI', 1, '[\"Read\"]')")
                }
            }
            val found: List<String> = check()
            assertEquals("OK MySQL 8.4", found.first().take("OK MySQL 8.4".length))
            assertEquals(listOf("OK 기본 에이전트가 등록되어 있습니다: kotlin-backend", "OK 분석을 맡을 에이전트가 등록되어 있습니다: issue-analyst"), found.takeLast(2))
            assertEquals(
                listOf(
                    "WARN 기본 에이전트가 이슈 분석을 맡는 것입니다: issue-analyst. 작업이 접수되지 않습니다.",
                    "WARN 분석을 맡을 에이전트가 작업을 맡는 것입니다: kotlin-backend. 이슈의 댓글로 분석할 수 없습니다.",
                ),
                check(mysql.jdbcUrl, mysql.username, mysql.password, AdeProperties(defaultAgent = "issue-analyst", defaultAnalyst = "kotlin-backend")).takeLast(2),
            )

            assertEquals(
                "WARN 기본 에이전트에 코드를 고칠 도구가 없습니다: reviewer. 작업이 접수되지 않습니다.",
                check(mysql.jdbcUrl, mysql.username, mysql.password, AdeProperties(defaultAgent = "reviewer")).last(),
            )

            val repositories = listOf(AdeProperties.Repository("octo/web", "main", defaultAgent = "web"), AdeProperties.Repository("octo/api", "main"))
            assertEquals(
                listOf("WARN 기본 에이전트가 아직 등록되지 않았습니다: web. 등록할 때까지 작업이 접수되지 않습니다.", "OK 기본 에이전트가 등록되어 있습니다: kotlin-backend"),
                check(mysql.jdbcUrl, mysql.username, mysql.password, AdeProperties(repositories, defaultAgent = "kotlin-backend")).takeLast(2),
            )

            // 서버가 table을 고치다 멈췄다. Flyway가 이렇게 적어 두고, 서버를 켤 때마다 여기서 멈춘다.
            mysql.createConnection("").use { connection ->
                connection.createStatement().use {
                    it.execute("create table flyway_schema_history (installed_rank int primary key, version varchar(50), success boolean not null)")
                    it.execute("insert into flyway_schema_history values (1, '1', true)")
                    assertEquals(found, check())
                    it.execute("insert into flyway_schema_history values (2, '2', false)")
                }
            }
            assertEquals("FAIL DB의 table을 고치다 실패한 적이 있어 서버가 뜨지 않습니다: V2", check()[1])
        }
    }

    private fun check(
        url: String?, username: String?, password: String?,
        properties: AdeProperties = AdeProperties(defaultAgent = "kotlin-backend", defaultAnalyst = "issue-analyst"),
    ): List<String> {
        val environment = MockEnvironment()
        listOf("url" to url, "username" to username, "password" to password).forEach { (name, value) -> value?.let { environment.setProperty("spring.datasource.$name", it) } }
        return DatabaseCheck(Settings(environment, properties)).run().map { "${it.level} ${it.message}" }
    }
}
