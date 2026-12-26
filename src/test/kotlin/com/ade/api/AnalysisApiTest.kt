package com.ade.api

import com.ade.MySqlTestConfiguration
import com.ade.application.RegisterAgent
import com.ade.testAgent
import com.ade.testAnalyst
import java.math.BigDecimal
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import org.junit.jupiter.api.AfterEach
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

// 접수와 조회만 본다. 실행은 RunNextAnalysisTest가 본다.
@Tag("db")
@Import(MySqlTestConfiguration::class)
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class AnalysisApiTest(
    @param:LocalServerPort private val port: Int,
    @param:Autowired private val jdbcClient: JdbcClient,
    @param:Autowired private val registerAgent: RegisterAgent,
) {
    private val http: HttpClient = HttpClient.newHttpClient()
    private val json = ObjectMapper()

    @BeforeEach
    @AfterEach
    fun clean() {
        listOf("analysis_question", "analysis_proposal", "analysis").forEach { jdbcClient.sql("delete from $it").update() }
        registerAgent.execute(testAnalyst())
        registerAgent.execute(testAnalyst(name = "other-analyst"))
        registerAgent.execute(testAgent(resource = "claude-main"))
    }

    @Test
    @DisplayName("접수하면 201과 QUEUED 분석을 돌려주고, 진행 중이면 200과 같은 분석이다. 끝났으면 새로 만든다")
    fun submitsAnalysis() {
        val response: HttpResponse<String> = post(REQUEST)
        assertEquals(201, response.statusCode(), response.body())
        val body: JsonNode = json.readTree(response.body())
        val id: String = body["id"].asString()
        assertEquals("/analyses/$id", response.headers().firstValue("Location").orElse(null))
        assertEquals("octo/sample 7 analyst QUEUED", "${body["repo"].asString()} ${body["issue"].asInt()} ${body["agent"].asString()} ${body["status"].asString()}")
        assertEquals(0, body["proposals"].size())
        assertEquals(body, json.readTree(get(id).body()))

        assertEquals("200 $id", post(REQUEST).let { "${it.statusCode()} ${json.readTree(it.body())["id"].asString()}" })
        assertProblem(post("""{"repo":"octo/sample","issue":7,"agent":"other-analyst"}"""), 409, "ADE-022")

        jdbcClient.sql("update analysis set status = 'FAILED'").update()
        assertEquals(201, post(REQUEST).statusCode())
    }

    @Test
    @DisplayName("같은 이슈의 분석을 동시에 여러 번 맡겨도 하나만 생긴다")
    fun submitsOnce() {
        val start = CyclicBarrier(20)
        val answers: List<String> = Executors.newFixedThreadPool(20).use { pool ->
            (1..20).map { pool.submit<String> { start.await(); post(REQUEST).let { "${it.statusCode()} ${json.readTree(it.body())["id"].asString()}" } } }.map { it.get() }
        }

        assertEquals(1, answers.map { it.substringAfter(' ') }.toSet().size)
        assertEquals(1, answers.count { it.startsWith("201") })
        assertEquals(1, jdbcClient.sql("select count(*) from analysis").query(Int::class.java).single())
    }

    @Test
    @DisplayName("끝난 분석을 조회하면 제안을 번호 순서로, 쓴 것과 함께 돌려준다")
    fun returnsResult() {
        val id: String = json.readTree(post(REQUEST).body())["id"].asString()
        jdbcClient.sql(
            """
            update analysis set status = 'SUCCEEDED', agent_version = 1, model = 'm1', resource_name = 'anthropic-key', resource_reason = '이유', reserved_usd = 1.2,
                   started_at = '2026-01-01 00:00:00', commit_id = 'abc', summary = '나눈다', model_calls = 2, tool_calls = 3, usage_complete = true,
                   input_tokens = 1, output_tokens = 2, cache_read_tokens = 3, cache_write_tokens = 4, estimated_cost_usd = 0.5, charged_usd = 0.5, finished_at = '2026-01-01 00:01:00'
            """,
        ).update()
        jdbcClient.sql("insert into analysis_proposal (analysis_id, proposal_number, scope, instruction, reason, evidence_files, after_number) values (?, 2, null, '둘째', '이유 2', '[]', 1), (?, 1, 'auth', '첫째', '이유 1', '[\"a.kt\"]', null)").params(id, id).update()
        jdbcClient.sql("insert into analysis_question (analysis_id, question_number, question, options, recommended, reason) values (?, 1, '무엇으로 할까', '[\"가\",\"나\"]', 2, '쉽다')").param(id).update()

        val expected = """
            {"id":"$id","repo":"octo/sample","issue":7,"agent":"analyst","status":"SUCCEEDED","cancelRequested":false,"waiting":null,"summary":"나눈다",
             "questions":[{"number":1,"question":"무엇으로 할까","options":["가","나"],"recommended":2,"reason":"쉽다","answer":null,"answeredAt":null}],
             "proposals":[{"number":1,"scope":"auth","instruction":"첫째","reason":"이유 1","evidenceFiles":["a.kt"],"after":null,"decision":null,"taskId":null,"decidedAt":null},
                          {"number":2,"scope":null,"instruction":"둘째","reason":"이유 2","evidenceFiles":[],"after":1,"decision":null,"taskId":null,"decidedAt":null}],
             "failureReason":null,"commit":"abc","agentVersion":1,"model":"m1","resource":"anthropic-key","resourceReason":"이유","modelCalls":2,"toolCalls":3,
             "usage":{"complete":true,"models":[{"model":"m1","inputTokens":1,"outputTokens":2,"cacheReadTokens":3,"cacheWriteTokens":4,"estimatedCostUsd":0.500000}]},
             "chargedUsd":0.500000,"startedAt":"2026-01-01T00:00:00Z","finishedAt":"2026-01-01T00:01:00Z"}
        """
        val found = json.readTree(get(id).body()) as ObjectNode
        found.remove("createdAt")
        assertEquals(json.readTree(expected), found)
    }

    @Test
    @DisplayName("기다리는 이유를 자원마다 보여 준다. 차례만 기다리면 없다")
    fun showsWhyWaiting() {
        val id: String = json.readTree(post(REQUEST).body())["id"].asString()
        assertEquals("null", json.readTree(get(id).body())["waiting"].toString())

        // 예산 100달러 가운데 1달러가 남아 1.2달러를 예약할 수 없다.
        jdbcClient.sql(
            "insert into analysis (id, repo, issue_number, agent_name, status, created_at, resource_name, charged_usd) " +
                "values ('ana_old', 'octo/sample', 999, 'analyst', 'SUCCEEDED', utc_timestamp(6), 'anthropic-key', 99)",
        ).update()
        val expected = """{"agentRegistered":true,"resources":[{"name":"anthropic-key","reason":"BUDGET","until":null}],"after":null,"stoppedBy":null,"restored":false,"disk":null}"""
        assertEquals(expected, json.readTree(get(id).body())["waiting"].toString())
    }

    @Test
    @DisplayName("기다리는 분석은 바로 취소하고, 실행 중이면 취소를 받아 둔다. 끝난 분석은 취소할 수 없다")
    fun cancelsAnalysis() {
        fun answer(response: HttpResponse<String>): String =
            json.readTree(response.body()).let { "${response.statusCode()} ${it["status"].asString()} ${it["cancelRequested"]} ${it["finishedAt"]?.isNull == false}" }

        val waiting: String = json.readTree(post(REQUEST).body())["id"].asString()
        assertEquals("200 CANCELED false true", answer(cancel(waiting)))
        assertProblem(cancel(waiting), 409, "ADE-026")
        assertProblem(cancel("ana_none"), 404, "ADE-021")

        // 취소했으므로 다른 에이전트로 맡길 수 있다.
        val running: String = json.readTree(post("""{"repo":"octo/sample","issue":7,"agent":"other-analyst"}""").body())["id"].asString()
        jdbcClient.sql("update analysis set status = 'RUNNING' where id = ?").param(running).update()
        repeat(2) { assertEquals("202 RUNNING true false", answer(cancel(running))) }
    }

    @Test
    @DisplayName("끝난 분석을 에이전트의 버전마다 모은다. 실행 중인 것과 시작하지 않은 것은 세지 않는다")
    fun summarizes() {
        // 예산만 달라도 새 버전이다. DB를 비우지 않는 table이라 지금의 버전부터 센다.
        val old: Int = registerAgent.execute(testAnalyst(budgetUsd = BigDecimal(2))).version
        val new: Int = registerAgent.execute(testAnalyst(budgetUsd = BigDecimal(3))).version
        fun insert(id: String, version: Int?, status: String, complete: Boolean?, cost: String?, charged: String?, seconds: Int) = jdbcClient.sql(
            """
            insert into analysis (id, repo, issue_number, agent_name, status, created_at, agent_version, model, started_at, finished_at, usage_complete,
                                  input_tokens, output_tokens, cache_read_tokens, cache_write_tokens, estimated_cost_usd, charged_usd)
            values (?, 'octo/sample', ?, 'analyst', ?, '2026-01-01', ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            """,
        ).params(
            listOf(id, insertedIssue++, status, version, version?.let { "m" }, version?.let { "2026-01-01 00:00:00" }, if (status == "RUNNING") null else "2026-01-01 00:00:$seconds", complete) +
                List(4) { if (cost == null) null else it + 1 } + listOf(cost, charged),
        ).update()
        insert("ana_1", old, "SUCCEEDED", true, "0.2", "0.2", 10)
        insert("ana_2", old, "SUCCEEDED", true, "0.4", "0.4", 21)
        insert("ana_3", old, "FAILED", false, "0.1", "1.2", 50)
        insert("ana_4", old, "INTERRUPTED", null, null, "1.2", 50)
        // 모델을 부르기 전에 실패했다. 쓴 것이 없는 것이 확실하다.
        insert("ana_5", old, "FAILED", null, null, "0", 50)
        insert("ana_6", new, "CANCELED", null, null, "1.2", 50)
        insert("ana_7", new, "RUNNING", null, null, null, 0)
        insert("ana_8", null, "CANCELED", null, null, null, 50)
        jdbcClient.sql(
            """
            insert into analysis_proposal (analysis_id, proposal_number, instruction, reason, evidence_files, decision, decided_at)
            values ('ana_1', 1, 'i', 'r', '[]', 'DISCARDED', '2026-01-01'), ('ana_1', 2, 'i', 'r', '[]', null, null),
                   ('ana_2', 1, 'i', 'r', '[]', 'DISCARDED', '2026-01-01'), ('ana_2', 2, 'i', 'r', '[]', null, null), ('ana_2', 3, 'i', 'r', '[]', null, null)
            """,
        ).update()

        val expected = """
            [{"agent":"analyst","agentVersion":$new,"model":"m","analyses":{"succeeded":0,"failed":0,"interrupted":0,"canceled":1},
              "proposals":{"accepted":0,"edited":0,"discarded":0,"undecided":0},"inputTokens":0,"outputTokens":0,"cacheReadTokens":0,"cacheWriteTokens":0,
              "estimatedCostUsd":0.000000,"unknownUsage":1,"averageCostUsd":null,"averageSeconds":null},
             {"agent":"analyst","agentVersion":$old,"model":"m","analyses":{"succeeded":2,"failed":2,"interrupted":1,"canceled":0},
              "proposals":{"accepted":0,"edited":0,"discarded":2,"undecided":3},"inputTokens":3,"outputTokens":6,"cacheReadTokens":9,"cacheWriteTokens":12,
              "estimatedCostUsd":0.700000,"unknownUsage":2,"averageCostUsd":0.300000,"averageSeconds":15}]
        """
        assertEquals(json.readTree(expected), json.readTree(get("summary").body()))
    }

    private var insertedIssue = 100

    @Test
    @DisplayName("맡길 수 없으면 이유를 구분한다")
    fun rejectsWrongRequests() {
        listOf(
            """{"issue":1,"agent":"analyst"}""", """{"repo":"none","issue":1,"agent":"analyst"}""", """{"repo":"octo/sample","issue":0,"agent":"analyst"}""", """{"repo":"octo/sample","issue":1}""",
        ).forEach { assertProblem(post(it), 400, "ADE-020") }
        assertProblem(post("""{"repo":"octo/none","issue":1,"agent":"analyst"}"""), 422, "ADE-002")
        assertProblem(post("""{"repo":"octo/sample","issue":1,"agent":"none"}"""), 422, "ADE-011")
        assertProblem(post("""{"repo":"octo/sample","issue":1,"agent":"kotlin-backend"}"""), 422, "ADE-019")
        assertProblem(get("ana_none"), 404, "ADE-021")
    }

    private fun post(body: String): HttpResponse<String> = http.send(
        HttpRequest.newBuilder(URI("http://127.0.0.1:$port/analyses")).header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(body)).build(),
        HttpResponse.BodyHandlers.ofString(),
    )

    private fun cancel(id: String): HttpResponse<String> =
        http.send(HttpRequest.newBuilder(URI("http://127.0.0.1:$port/analyses/$id/cancel")).POST(HttpRequest.BodyPublishers.noBody()).build(), HttpResponse.BodyHandlers.ofString())

    private fun get(id: String): HttpResponse<String> =
        http.send(HttpRequest.newBuilder(URI("http://127.0.0.1:$port/analyses/$id")).build(), HttpResponse.BodyHandlers.ofString())

    private fun assertProblem(response: HttpResponse<String>, status: Int, code: String) =
        assertEquals("$status $code", "${response.statusCode()} ${json.readTree(response.body())["code"]?.asString()}")

    companion object {
        private const val REQUEST = """{"repo":"octo/sample","issue":7,"agent":"analyst"}"""
    }
}
