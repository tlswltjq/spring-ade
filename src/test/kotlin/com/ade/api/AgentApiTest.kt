package com.ade.api

import com.ade.MySqlTestConfiguration
import com.ade.domain.AgentNotRegisteredException
import com.ade.domain.AgentNotSuitableException
import com.ade.domain.AgentReader
import com.ade.domain.RegisteredAgent
import com.ade.domain.TaskId
import com.ade.domain.TaskReader
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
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
    @param:Autowired private val agentReader: AgentReader,
    @param:Autowired private val taskReader: TaskReader,
) {
    private val http: HttpClient = HttpClient.newHttpClient()
    private val json = ObjectMapper()

    // 같은 DB를 쓰는 다른 테스트가 기본 에이전트를 CLAUDE_CLI로 등록할 수 있게, 끝난 뒤에도 지운다.
    @BeforeEach
    @AfterEach
    fun clean() {
        listOf("task_attempt", "issue_request", "reply", "pull_request", "task_fix", "task_prior", "task", "agent_version", "agent").forEach { jdbcClient.sql("delete from $it").update() }
    }

    @Test
    @DisplayName("등록하면 1번 버전이고, 고치면 버전이 하나 는다. 같은 내용을 다시 보내면 그대로다")
    fun registersVersions() {
        val first: JsonNode = put("backend", """{"model":"m1","resources":["claude-main"]}""")
        assertEquals(
            json.readTree(
                """
                {"name":"backend","version":1,"executor":"CLAUDE_CLI","model":"m1","role":null,
                 "allowedTools":[${DEFAULT_TOOLS.joinToString { "\"$it\"" }}],
                 "selection":"FIXED","resources":["claude-main"],"timeLimitMinutes":30,"budgetUsd":5,"fallback":null}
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
        put("other", CODER)
        listOf("backend" to "", "with-fallback" to ""","fallback":"other"""").forEach { (name, fallback) ->
            val versions: List<Int> = together((1..10).map { """{"model":"m$it","resources":["claude-main"]$fallback}""" }) { put(name, it)["version"].asInt() }
            assertEquals((1..10).toList(), versions.sorted(), name)
        }
    }

    @Test
    @DisplayName("두 에이전트가 동시에 서로를 fallback으로 적으면 하나만 된다")
    fun rejectsMutualFallback() {
        repeat(20) { round ->
            clean()
            listOf("a", "b").forEach { put(it, CODER) }
            val statuses: List<Int> = together(listOf("a" to "b", "b" to "a")) { (name, fallback) ->
                send(name, """{"model":"m1","resources":["claude-main"],"fallback":"$fallback"}""").statusCode()
            }
            assertEquals(listOf(200, 422), statuses.sorted(), "round $round")
        }
    }

    @Test
    @DisplayName("쓸 수 없는 fallback을 적은 요청이 겹쳐도 모두 같은 이유로 거절한다")
    fun rejectsUnsuitableFallbackTogether() {
        put("other", CODER)
        repeat(10) { round ->
            // 등록하지 않은 이름, 그리고 작업을 맡지 않는 실행기에 적은 이름
            listOf("""{"model":"m1","resources":["claude-main"],"fallback":"none"}""", ANALYST.dropLast(1) + ""","fallback":"other"}""").forEach { body ->
                val statuses: List<Int> = together((1..10).toList()) { send("a", body).statusCode() }
                assertEquals(setOf(422), statuses.toSet(), "round $round, $body")
            }
        }
    }

    // 한 번에 보내고 모두 끝나기를 기다린다.
    private fun <T, R> together(inputs: List<T>, action: (T) -> R): List<R> {
        val barrier = CyclicBarrier(inputs.size)
        return Executors.newVirtualThreadPerTaskExecutor().use { executor ->
            inputs.map { input ->
                executor.submit<R> {
                    barrier.await()
                    action(input)
                }
            }.map { it.get() }
        }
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

    @Test
    @DisplayName("이슈를 분석하는 에이전트(SPRING_AI)는 도구를 적지 않으면 읽기 도구 전부를 쓴다. 일부만 적을 수도 있다")
    fun registersAnalysisAgent() {
        assertEquals(
            json.readTree(
                """
                {"name":"analyst","version":1,"executor":"SPRING_AI","model":"claude-opus-5-6","role":null,
                 "allowedTools":["list_files","read_file","search_text","read_issue"],
                 "selection":"FIXED","resources":["anthropic-key"],"timeLimitMinutes":30,"budgetUsd":1,"fallback":null}
                """,
            ),
            withoutTime(put("analyst", ANALYST)),
        )
        val narrowed: JsonNode = put("analyst", """{"executor":"SPRING_AI","model":"claude-opus-5-6","selection":"AUTOMATIC","allowedTools":["read_file"]}""")
        assertEquals("2 [\"read_file\"]", "${narrowed["version"]} ${narrowed["allowedTools"]}")
    }

    @Test
    @DisplayName("SPRING_AI는 읽기 도구, 가격이 있는 모델, API key만 받는다. 어기면 이유에 맞는 코드로 거절하고 저장하지 않는다")
    fun rejectsAnalysisAgent() {
        listOf(
            """{"executor":"SPRING_AI","model":"claude-opus-5-6","resources":["anthropic-key"],"allowedTools":["read_file","Edit"]}""" to "422 ADE-016",
            """{"executor":"SPRING_AI","model":"claude-opus-5-6","resources":["anthropic-key"],"allowedTools":["read_file(*)"]}""" to "422 ADE-016",
            """{"executor":"SPRING_AI","model":"claude-opus-5-6","resources":["anthropic-key"],"allowedTools":[]}""" to "400 ADE-009",
            """{"executor":"SPRING_AI","model":"no-price","resources":["anthropic-key"]}""" to "422 ADE-017",
            """{"executor":"SPRING_AI","model":"claude-opus-5-6","resources":["claude-main"]}""" to "422 ADE-014",
        ).forEach { (body, expected) ->
            val response: HttpResponse<String> = send("analyst", body)
            assertEquals(expected, "${response.statusCode()} ${json.readTree(response.body())["code"].asString()}", body)
        }
        assertEquals("[]", get("/agents").body())
    }

    @Test
    @DisplayName("CODEX_CLI는 hook이 알아듣는 표기의 도구, 가격이 있는 모델, OpenAI의 API key만 받는다. 작업을 맡을 수 있다")
    fun registersCodexAgent() {
        fun body(tools: String, model: String = "gpt-6.2-sol", resource: String = "openai-key") =
            """{"executor":"CODEX_CLI","model":"$model","resources":["$resource"],"allowedTools":[$tools]}"""
        listOf(
            body("\"WebFetch\"") to "422 ADE-016",
            body("\"Edit(src/**)\"") to "422 ADE-016",
            body("\"Bash(npm run test:*)\"") to "422 ADE-016",
            body("\"Bash(git * main)\"") to "422 ADE-016",
            body("\"Bash(*)\"") to "422 ADE-016",
            body("\"Bash(cat 'a b')\"") to "422 ADE-016",
            body("\"Edit\"", model = "no-price") to "422 ADE-017",
            body("\"Edit\"", resource = "claude-main") to "422 ADE-014",
        ).forEach { (body, expected) ->
            val response: HttpResponse<String> = send("codex", body)
            assertEquals(expected, "${response.statusCode()} ${json.readTree(response.body())["code"].asString()}", body)
        }
        assertEquals("[]", get("/agents").body())

        // 적지 않았을 때의 도구는 CLAUDE_CLI와 같다.
        val defaults: JsonNode = put("codex", """{"executor":"CODEX_CLI","model":"gpt-6.2-sol","resources":["openai-key"]}""")
        assertEquals(DEFAULT_TOOLS, defaults["allowedTools"].toList().map { it.asString() })
        put("codex", body("\"Bash\",\"Bash(./gradlew -p auth test)\""))

        assertEquals(201, submit("""{"repo":"octo/sample","issue":1,"agent":"codex"}""").statusCode())
        assertThrows(AgentNotSuitableException::class.java) { agentReader.readForAnalysis("codex") }
    }

    @Test
    @DisplayName("fallback에는 등록한, 작업을 맡는 다른 에이전트만 적는다. 돌고 도는 연결은 거절한다")
    fun registersFallback() {
        fun coder(fallback: String) = """{"model":"m1","resources":["claude-main"],"fallback":"$fallback"}"""
        put("analyst", ANALYST)
        put("c", CODER)

        assertEquals("c", put("b", coder("c"))["fallback"].asString())
        assertEquals("1 b", put("a", coder("b")).let { "${it["version"]} ${it["fallback"].asString()}" })
        assertEquals("2 null", put("b", CODER).let { "${it["version"]} ${it["fallback"]}" })
        put("b", coder("c"))
        listOf("none", "analyst", "c", "b", "a").forEach { assertProblem(send("c", coder(it)), 422, "ADE-030") }
        assertProblem(send("c", coder("None!")), 400, "ADE-009")
        assertProblem(send("analyst", ANALYST.dropLast(1) + ""","fallback":"c"}"""), 422, "ADE-030")
        assertEquals("1", json.readTree(get("/agents/c").body()).single()["version"].toString())
    }

    @Test
    @DisplayName("코드를 고치는 에이전트는 읽기만 하는 에이전트에 이을 수 없다. 이은 뒤에 도구를 빼면 실행할 때 건너뛴다")
    fun rejectsReadOnlyFallback() {
        fun body(tools: String, fallback: String? = null) = """{"model":"m1","resources":["claude-main"],"allowedTools":[$tools],"fallback":${fallback?.let { "\"$it\"" }}}"""
        put("reader", body("\"Read\",\"Bash(git diff *)\""))
        put("c", CODER)
        assertProblem(send("a", body("\"Edit\"", "reader")), 422, "ADE-030")
        assertEquals("reader", put("other-reader", body("\"Read\"", "reader"))["fallback"].asString())
        put("b", body("\"Edit\"", "c"))
        put("a", body("\"Edit\"", "b"))

        val id = TaskId(json.readTree(submit("""{"repo":"octo/sample","issue":1,"agent":"a"}""").body())["id"].asString())
        put("b", body("\"Read\"", "c"))
        assertEquals(listOf("a", "c"), agentReader.findAllFor(taskReader.read(id)).map { it.profile.name })
        assertProblem(submit("""{"repo":"octo/sample","issue":2,"agent":"b"}"""), 422, "ADE-019")
    }

    @Test
    @DisplayName("이미 등록한 이름의 실행기는 어느 쪽으로도 바꿀 수 없고, 버전도 늘지 않는다")
    fun rejectsChangingExecutor() {
        put("backend", CODER)
        put("analyst", ANALYST)

        assertProblem(send("backend", ANALYST), 409, "ADE-018")
        assertProblem(send("analyst", CODER), 409, "ADE-018")
        assertEquals(
            listOf("analyst 1 SPRING_AI", "backend 1 CLAUDE_CLI"),
            json.readTree(get("/agents").body()).toList().map { "${it["name"].asString()} ${it["version"]} ${it["executor"].asString()}" },
        )
    }

    @Test
    @DisplayName("작업은 SPRING_AI 에이전트에 맡길 수 없다. 기본 에이전트가 SPRING_AI여도 거절하고, 에이전트를 적지 않은 옛 작업은 기다리게 둔다")
    fun rejectsTaskForAnalysisAgent() {
        put("backend", CODER)
        put("kotlin-backend", ANALYST)

        assertProblem(submit("""{"repo":"octo/sample","issue":1,"agent":"kotlin-backend"}"""), 422, "ADE-019")
        assertProblem(submit("""{"repo":"octo/sample","issue":1}"""), 422, "ADE-019")
        assertEquals(0, jdbcClient.sql("select count(*) from task").query(Int::class.java).single())

        val id: String = json.readTree(submit("""{"repo":"octo/sample","issue":1,"agent":"backend"}""").body())["id"].asString()
        jdbcClient.sql("update task set agent_name = null").update()
        assertEquals("""{"agentRegistered":false,"resources":[],"after":[],"stoppedBy":[],"restored":false,"disk":null}""", json.readTree(get("/tasks/$id").body())["waiting"].toString())
    }

    @Test
    @DisplayName("분석을 맡을 에이전트는 SPRING_AI의 마지막 버전이다. 등록하지 않았거나 CLAUDE_CLI면 예외다")
    fun findsAnalysisAgent() {
        put("backend", CODER)
        put("analyst", ANALYST)
        put("analyst", """{"executor":"SPRING_AI","model":"claude-sonnet-5-6","resources":["anthropic-key"]}""")

        val agent: RegisteredAgent = agentReader.readForAnalysis("analyst")
        assertEquals("2 claude-sonnet-5-6", "${agent.version} ${agent.profile.model}")
        assertThrows(AgentNotRegisteredException::class.java) { agentReader.readForAnalysis("none") }
        assertThrows(AgentNotSuitableException::class.java) { agentReader.readForAnalysis("backend") }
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

    private fun submit(body: String): HttpResponse<String> = http.send(
        HttpRequest.newBuilder(URI("http://127.0.0.1:$port/tasks")).header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(body)).build(),
        HttpResponse.BodyHandlers.ofString(),
    )

    private fun get(path: String): HttpResponse<String> =
        http.send(HttpRequest.newBuilder(URI("http://127.0.0.1:$port$path")).build(), HttpResponse.BodyHandlers.ofString())

    private fun assertProblem(response: HttpResponse<String>, status: Int, code: String) {
        assertEquals("$status $code", "${response.statusCode()} ${json.readTree(response.body())["code"].asString()}")
    }

    companion object {
        private const val CODER = """{"model":"m1","resources":["claude-main"]}"""
        private const val ANALYST = """{"executor":"SPRING_AI","model":"claude-opus-5-6","resources":["anthropic-key"],"budgetUsd":1}"""
        private val DEFAULT_TOOLS: List<String> = listOf("Read", "Edit", "Write") +
            listOf("./gradlew", "git status", "git diff", "git log", "git show", "git ls-files", "git blame", "rm", "mv", "npm", "npx", "node", "pnpm", "yarn", "python", "python3", "pip", "pytest", "uv", "go", "mvn", "./mvnw").map { "Bash($it *)" }
    }
}
