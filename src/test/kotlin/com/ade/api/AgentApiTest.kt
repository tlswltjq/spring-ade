package com.ade.api

import com.ade.MySqlTestConfiguration
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.context.annotation.Import
import org.springframework.jdbc.core.simple.JdbcClient
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ObjectMapper
import tools.jackson.databind.node.ObjectNode

// 에이전트의 등록과 조회. 자원은 테스트의 application.yml에 있다.
@Tag("db")
@Import(MySqlTestConfiguration::class)
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class AgentApiTest(
    @param:LocalServerPort private val port: Int,
    @param:Autowired private val jdbcClient: JdbcClient,
) {
    private val http: HttpClient = HttpClient.newHttpClient()
    private val json = ObjectMapper()

    @BeforeEach
    fun clean() {
        listOf("task_attempt", "task", "agent_version", "agent").forEach { jdbcClient.sql("delete from $it").update() }
    }

    @Test
    @DisplayName("등록하면 1번 버전이고, 고치면 버전이 하나 는다. 같은 내용을 다시 보내면 그대로다")
    fun registersVersions() {
        val first: JsonNode = put("backend", """{"model":"m1","resources":["claude-main"]}""")
        assertEquals(
            json.readTree(
                """
                {"name":"backend","version":1,"executor":"CLAUDE_CLI","model":"m1","role":null,
                 "allowedTools":["Read","Edit","Write","Bash(./gradlew *)","Bash(git status *)","Bash(git diff *)"],
                 "selection":"FIXED","resources":["claude-main"],"timeLimitMinutes":30,"budgetUsd":5}
                """,
            ),
            withoutTime(first),
        )
        assertEquals(1, put("backend", """{"model":"m1","resources":["claude-main"],"budgetUsd":5.00}""")["version"].asInt())

        val changed = """{"executor":"CLAUDE_CLI","model":"m2","role":"역할 \"둘\"","allowedTools":["Edit","Bash(rm *)"],"selection":"FIXED","resources":["anthropic-key"],"timeLimitMinutes":5,"budgetUsd":1.5}"""
        assertEquals(2, put("backend", changed)["version"].asInt())
        assertEquals(2, put("backend", changed)["version"].asInt())
        put("another", """{"model":"m1","resources":["claude-main"]}""")

        val versions: JsonNode = json.readTree(get("/agents/backend").body())
        assertEquals(listOf(2, 1), versions.toList().map { it["version"].asInt() })
        assertEquals("""m2 역할 "둘" ["Edit","Bash(rm *)"] ["anthropic-key"] 5 1.5""", with(versions[0]) {
            "${this["model"].asString()} ${this["role"].asString()} ${this["allowedTools"]} ${this["resources"]} ${this["timeLimitMinutes"]} ${this["budgetUsd"].decimalValue().stripTrailingZeros()}"
        })
        assertEquals("m1", versions[1]["model"].asString())
        assertEquals(listOf("another 1", "backend 2"), json.readTree(get("/agents").body()).toList().map { "${it["name"].asString()} ${it["version"]}" })
        assertProblem(get("/agents/none"), 404, "ADE-010")
    }

    @Test
    @DisplayName("동시에 고쳐도 버전이 겹치거나 빠지지 않는다")
    fun numbersConcurrentVersions() {
        val barrier = CyclicBarrier(10)
        val versions: List<Int> = Executors.newVirtualThreadPerTaskExecutor().use { executor ->
            (1..10).map {
                executor.submit<Int> {
                    barrier.await()
                    put("backend", """{"model":"m$it","resources":["claude-main"]}""")["version"].asInt()
                }
            }.map { it.get() }
        }
        assertEquals((1..10).toList(), versions.sorted())
    }

    @Test
    @DisplayName("쓸 수 없는 자원이나 올바르지 않은 값은 이유에 맞는 코드로 거절하고 저장하지 않는다")
    fun rejects() {
        listOf(
            """{"model":"m","resources":["none"]}""" to "422 ADE-013",
            """{"model":"m","resources":["openai-key"]}""" to "422 ADE-014",
            """{"model":"m","resources":["anthropic-key"],"budgetUsd":84}""" to "422 ADE-015",
            """{"model":"m","selection":"ORDERED","resources":["claude-main","openai-key"]}""" to "422 ADE-014",
            """{"model":"m","selection":"ORDERED"}""" to "400 ADE-009",
            """{"model":"m","selection":"AUTOMATIC","resources":["claude-main"]}""" to "400 ADE-009",
            """{"resources":["claude-main"]}""" to "400 ADE-009",
            """{"model":"--help","resources":["claude-main"]}""" to "400 ADE-009",
            """{"model":"m"}""" to "400 ADE-009",
            """{"model":"m","resources":["claude-main","anthropic-key"]}""" to "400 ADE-009",
            """{"model":"m","resources":["claude-main"],"allowedTools":[]}""" to "400 ADE-009",
            """{"model":"m","resources":["claude-main"],"allowedTools":["--dangerously-skip-permissions"]}""" to "400 ADE-009",
            """{"model":"m","resources":["claude-main"],"allowedTools":[null]}""" to "400 ADE-900",
            """{"model":"m","resources":[null]}""" to "400 ADE-900",
            """{"model":"m","resources":["claude-main"],"role":" "}""" to "400 ADE-009",
            """{"model":"m","resources":["claude-main"],"timeLimitMinutes":0}""" to "400 ADE-009",
            """{"model":"m","resources":["claude-main"],"timeLimitMinutes":9223372036854775807}""" to "400 ADE-009",
            """{"model":"m","resources":["claude-main"],"budgetUsd":0}""" to "400 ADE-009",
            """{"model":"m","resources":["claude-main"],"budgetUsd":0.001}""" to "400 ADE-009",
            """{"model":"m","resources":["claude-main"],"executor":"none"}""" to "400 ADE-900",
        ).forEach { (body, expected) ->
            val response: HttpResponse<String> = send("backend", body)
            assertEquals(expected, "${response.statusCode()} ${json.readTree(response.body())["code"].asString()}", body)
        }
        assertProblem(send("Backend", """{"model":"m","resources":["claude-main"]}"""), 400, "ADE-009")
        assertEquals("[]", get("/agents").body())
    }

    private fun withoutTime(agent: JsonNode): JsonNode = (agent.deepCopy() as ObjectNode).apply { remove("registeredAt") }

    private fun put(name: String, body: String): JsonNode = send(name, body).let {
        assertEquals(200, it.statusCode(), it.body())
        json.readTree(it.body())
    }

    private fun send(name: String, body: String): HttpResponse<String> = http.send(
        HttpRequest.newBuilder(URI("http://127.0.0.1:$port/agents/$name")).header("Content-Type", "application/json")
            .PUT(HttpRequest.BodyPublishers.ofString(body)).build(),
        HttpResponse.BodyHandlers.ofString(),
    )

    private fun get(path: String): HttpResponse<String> =
        http.send(HttpRequest.newBuilder(URI("http://127.0.0.1:$port$path")).build(), HttpResponse.BodyHandlers.ofString())

    private fun assertProblem(response: HttpResponse<String>, status: Int, code: String) {
        assertEquals("$status $code", "${response.statusCode()} ${json.readTree(response.body())["code"].asString()}")
    }
}
