package com.ade.api

import com.ade.MySqlTestConfiguration
import com.ade.application.RegisterAgent
import com.ade.testAgent
import com.ade.testAnalyst
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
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

// 이슈 7의 분석이 제안 둘을 냈다. 1번은 scope가 auth고, 2번은 billing이다.
@Tag("db")
@Import(MySqlTestConfiguration::class)
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class ProposalApiTest(
    @param:LocalServerPort private val port: Int,
    @param:Autowired private val jdbcClient: JdbcClient,
    @param:Autowired private val registerAgent: RegisterAgent,
) {
    private val http: HttpClient = HttpClient.newHttpClient()
    private val json = ObjectMapper()

    @BeforeEach
    fun saveAnalysis() {
        clean()
        registerAgent.execute(testAnalyst())
        registerAgent.execute(testAgent(resource = "claude-main"))
        registerAgent.execute(testAgent(name = "other", resource = "claude-main"))
        jdbcClient.sql("insert into analysis (id, repo, issue_number, agent_name, status, created_at) values ('ana_1', 'octo/sample', 7, 'analyst', 'SUCCEEDED', utc_timestamp(6))").update()
        jdbcClient.sql(
            "insert into analysis_proposal (analysis_id, proposal_number, scope, instruction, reason, evidence_files) " +
                "values ('ana_1', 1, 'auth', '인증을 고친다', '이유', '[]'), ('ana_1', 2, 'billing', '결제를 고친다', '이유', '[]')",
        ).update()
    }

    @AfterEach
    fun clean() = listOf("analysis_question", "analysis_proposal", "analysis", "issue_request", "reply", "pull_request", "task_fix", "task_prior", "task").forEach { jdbcClient.sql("delete from $it").update() }

    @Test
    @DisplayName("그대로 맡기면 작업을 만들고 제안에 적는다. 다시 맡기면 작업이 끝났어도 같은 작업이다")
    fun acceptsAsIs() {
        val response: HttpResponse<String> = post("1/accept")
        val task: JsonNode = json.readTree(response.body())
        val id: String = task["id"].asString()
        assertEquals("201 /tasks/$id", "${response.statusCode()} ${response.headers().firstValue("Location").orElse(null)}")
        assertEquals(
            "octo/sample 7 auth 인증을 고친다 kotlin-backend QUEUED",
            listOf("repo", "issue", "scope", "instruction", "agent", "status").joinToString(" ") { task[it].asString() },
        )
        assertEquals(listOf("ACCEPTED|$id", "null|null"), decisions())

        assertEquals("200 $id", answer(post("1/accept")))
        jdbcClient.sql("update task set status = 'FAILED'").update()
        assertEquals("200 $id", answer(post("1/accept", """{"scope":"auth","agent":"kotlin-backend"}""")))

        // 설정이 바뀌어 그 저장소와 에이전트로는 새로 맡길 수 없게 되어도 같다.
        jdbcClient.sql("update analysis set repo = 'octo/gone'").update()
        jdbcClient.sql("update task set agent_name = 'other'").update()
        assertEquals("200 $id", answer(post("1/accept")))
        jdbcClient.sql("update task set agent_name = 'kotlin-backend'").update()

        listOf("""{"scope":"other"}""", """{"instruction":"다르게 고친다"}""", """{"agent":"other"}""").forEach { assertEquals("409 ADE-025", answer(post("1/accept", it))) }
        assertEquals("409 ADE-025", answer(post("1/discard")))
        assertEquals(listOf("ACCEPTED|$id", "null|null"), decisions())
        assertEquals(1, taskCount())
    }

    @Test
    @DisplayName("고쳐서 맡기면 고친 내용으로 작업을 만들고 EDITED로 적는다. 제안의 글은 그대로다. 에이전트만 고르면 고친 것이 아니다")
    fun acceptsEdited() {
        val edited: JsonNode = json.readTree(post("1/accept", """{"scope":"login","instruction":"로그인만 고친다","agent":"other"}""").body())
        assertEquals("login 로그인만 고친다 other", "${edited["scope"].asString()} ${edited["instruction"].asString()} ${edited["agent"].asString()}")
        val chosen: JsonNode = json.readTree(post("2/accept", """{"agent":"other"}""").body())

        assertEquals(listOf("EDITED|${edited["id"].asString()}", "ACCEPTED|${chosen["id"].asString()}"), decisions())
        // 맡긴 것과 고친 것을 따로 모은다.
        jdbcClient.sql("update analysis set agent_version = 1, model = 'm', started_at = created_at, finished_at = created_at").update()
        val summary: JsonNode = json.readTree(http.send(HttpRequest.newBuilder(uri("/analyses/summary")).build(), HttpResponse.BodyHandlers.ofString()).body())
        assertEquals("""{"accepted":1,"edited":1,"discarded":0,"undecided":0}""", summary[0]["proposals"].toString())
        assertEquals("auth 인증을 고친다", analysis()["proposals"][0].let { "${it["scope"].asString()} ${it["instruction"].asString()}" })
    }

    @Test
    @DisplayName("버리면 작업을 만들지 않는다. 다시 버려도 되고, 맡길 수는 없다")
    fun discards() {
        repeat(2) { assertEquals(200, post("2/discard").statusCode()) }

        assertEquals("409 ADE-025", answer(post("2/accept")))
        assertEquals(listOf("null|null", "DISCARDED|null"), decisions())
        assertEquals(0, taskCount())
    }

    @Test
    @DisplayName("같은 제안을 동시에 여러 번 맡겨도 작업은 하나만 생긴다")
    fun acceptsOnce() {
        val same: List<String> = atOnce { post("1/accept") }
        assertEquals(1, same.map { it.substringAfter(' ') }.toSet().size, "$same")
        assertEquals(1, same.count { it.startsWith("201") }, "$same")
        assertEquals(1, taskCount())

        // 저마다 다른 범위로 고쳐 작업의 유일 제약에는 걸리지 않는다.
        val different: List<String> = atOnce { post("2/accept", """{"scope":"part-$it"}""") }
        assertEquals(1, different.count { it.startsWith("201") }, "$different")
        assertEquals(19, different.count { it == "409 ADE-025" }, "$different")
        assertEquals(2, taskCount())
    }

    @Test
    @DisplayName("버리기와 맡기기, 겹치는 범위로 고쳐 맡기기가 섞여도 하나만 정해지고, 나머지는 200이나 409다")
    fun decidesOnce() {
        // deadlock은 매번 나지 않아 되풀이한다.
        repeat(20) { round ->
            saveAnalysis()
            val answers: List<String> = atOnce {
                when {
                    it == 1 -> post("1/discard")
                    round % 2 == 0 -> post("1/accept")
                    else -> post("1/accept", """{"scope":"part-${it % 3}"}""")
                }
            }
            assertEquals(emptyList<String>(), answers.map { it.substringBefore(' ') }.filterNot { it in listOf("200", "201", "409") }, "$round")
            assertEquals(decisions().count { "|tsk_" in it }, taskCount(), "$round")
        }
    }

    @Test
    @DisplayName("같은 작업이 이미 진행 중이면 그 작업에 잇는다. 지시가 다르면 거절하고 제안은 정하지 않은 채로 둔다")
    fun linksActiveTask() {
        val id: String = json.readTree(send("/tasks", """{"repo":"octo/sample","issue":7,"scope":"auth","instruction":"인증을 고친다","acknowledged":["ana_1:PROPOSALS"]}""").body())["id"].asString()
        send("/tasks", """{"repo":"octo/sample","issue":7,"scope":"billing","instruction":"다른 지시","acknowledged":["ana_1:PROPOSALS"]}""")

        assertEquals("200 $id", answer(post("1/accept")))
        assertEquals("409 ADE-005", answer(post("2/accept")))
        assertEquals(listOf("ACCEPTED|$id", "null|null"), decisions())
        assertEquals(2, taskCount())
    }

    @Test
    @DisplayName("없는 제안과 틀린 값을 구분한다")
    fun rejectsWrongRequests() {
        listOf("accept", "discard").forEach {
            assertEquals("404 ADE-024", answer(post("3/$it")))
            assertEquals("404 ADE-021", answer(send("/analyses/ana_none/proposals/1/$it", "{}")))
        }
        listOf("""{"scope":""}""", """{"scope":"A"}""", """{"instruction":" "}""").forEach { assertEquals("400 ADE-001", answer(post("1/accept", it))) }
        assertEquals("422 ADE-011", answer(post("1/accept", """{"agent":"none"}""")))
        assertEquals("422 ADE-019", answer(post("1/accept", """{"agent":"analyst"}""")))
        assertEquals(listOf("null|null", "null|null"), decisions())
    }

    @Test
    @DisplayName("질문에 모두 답해야 맡길 수 있고, 답은 지시 뒤에 붙는다. 답은 한 번만 정한다")
    fun appliesAnswers() {
        (1..2).forEach { ask(it) }
        assertEquals("409 ADE-036", answer(post("1/accept")))
        assertEquals("200", answerQuestion(1, """{"option":2}"""))
        assertEquals("409 ADE-036", answer(post("1/accept")))
        assertEquals("200", answerQuestion(2, """{"text":" 직접 적은 답 "}"""))

        // 같은 답은 다시 보내도 된다.
        assertEquals(listOf("200", "200"), listOf(answerQuestion(1, """{"text":"나"}"""), answerQuestion(2, """{"text":"직접 적은 답"}""")))
        assertEquals("409 ADE-035", answerQuestion(1, """{"option":1}"""))
        assertEquals(listOf("404 ADE-034", "404 ADE-034", "404 ADE-034"), listOf(answerQuestion(3, """{"option":1}"""), answerQuestion(1, """{"option":3}"""), answerQuestion(1, """{"option":0}""")))
        listOf("{}", """{"option":1,"text":" "}""", """{"option":1,"text":"${"가".repeat(492)}"}""", """{"text":" "}""", """{"text":"${"가".repeat(501)}"}""").forEach { assertEquals("400 ADE-033", answerQuestion(1, it)) }
        assertEquals(listOf("나", "직접 적은 답"), analysis()["questions"].values().map { it["answer"].asString() })

        val answers = "\n\n사람이 정한 것:\n- 질문 1\n  답: 나\n- 질문 2\n  답: 직접 적은 답"
        val task: JsonNode = json.readTree(post("1/accept").body())
        assertEquals("인증을 고친다$answers", task["instruction"].asString())
        assertEquals("200 ${task["id"].asString()}", answer(post("1/accept")))
        // 답을 바꾸려고 지시를 고쳤으면 고친 지시가 앞선다. 답을 붙인 길이도 작업의 지시로 적을 수 있는 길이까지다.
        assertEquals("400 ADE-038", answer(post("2/accept", """{"instruction":"${"가".repeat(3950)}"}""")))
        val edited: String = json.readTree(post("2/accept", """{"instruction":"다르게 한다"}""").body())["instruction"].asString()
        assertEquals("다르게 한다\n\n사람이 앞서 정한 것. 위의 지시와 다르면 위의 지시를 따른다:" + answers.substringAfter("정한 것:"), edited)
        assertEquals(listOf("ACCEPTED", "EDITED"), decisions().map { it.substringBefore('|') })
    }

    @Test
    @DisplayName("고른 선택지에 조건을 덧붙이면 둘 다 지시에 붙는다. 조건까지 같아야 같은 답이다. 합친 답은 500자까지다")
    fun addsCondition() {
        (1..2).forEach { ask(it) }
        val head = "가\n덧붙인 말: "
        repeat(2) { assertEquals("200", answerQuestion(1, """{"option":2,"text":" 관리자는\n뺀다 "}""")) }
        listOf("""{"option":2}""", """{"text":"관리자는"}""", """{"option":1,"text":"관리자는\n뺀다"}""").forEach { assertEquals("409 ADE-035", answerQuestion(1, it)) }
        assertEquals("404 ADE-034", answerQuestion(1, """{"option":3,"text":"조건"}"""))
        assertEquals("400 ADE-033", answerQuestion(2, """{"option":1,"text":"${"나".repeat(501 - head.length)}"}"""))
        assertEquals("200", answerQuestion(2, """{"option":1,"text":"${"나".repeat(500 - head.length)}"}"""))
        assertEquals("나\n덧붙인 말: 관리자는\n뺀다", analysis()["questions"][0]["answer"].asString())

        val instruction: String = json.readTree(post("1/accept").body())["instruction"].asString()
        assertEquals("인증을 고친다\n\n사람이 정한 것:\n- 질문 1\n  답: 나\n  덧붙인 말: 관리자는\n  뺀다\n- 질문 2\n  답: 가\n  덧붙인 말: ${"나".repeat(500 - head.length)}", instruction)
    }

    @Test
    @DisplayName("같은 질문에 동시에 다르게 답해도 하나만 정해진다")
    fun answersOnce() {
        ask(1)
        val start = CyclicBarrier(20)
        val answers: List<String> = Executors.newFixedThreadPool(20).use { pool -> (1..20).map { pool.submit<String> { start.await(); answerQuestion(1, """{"text":"답 $it"}""") } }.map { it.get() } }
        assertEquals(mapOf("200" to 1, "409 ADE-035" to 19), answers.groupingBy { it }.eachCount())
    }

    @Test
    @DisplayName("먼저 할 제안을 맡겨야 다음 제안을 맡길 수 있고, 그 작업을 기다린다. 버렸으면 그 앞의 제안을 기다린다")
    fun keepsOrder() {
        jdbcClient.sql("insert into analysis_proposal (analysis_id, proposal_number, scope, instruction, reason, evidence_files, after_number) values ('ana_1', 3, 'web', '화면을 고친다', '이유', '[]', 2)").update()
        jdbcClient.sql("update analysis_proposal set after_number = 1 where proposal_number = 2").update()

        assertEquals("409 ADE-037", answer(post("3/accept")))
        post("2/discard")
        assertEquals("409 ADE-037", answer(post("3/accept")))
        assertEquals(listOf("null|null", "DISCARDED|null", "null|null"), decisions())

        val first: String = json.readTree(post("1/accept").body())["id"].asString()
        val last: JsonNode = json.readTree(post("3/accept").body())
        assertEquals(first, last["after"].single().asString())
        assertEquals("200 ${last["id"].asString()}", answer(post("3/accept")))
    }

    @Test
    @DisplayName("앞의 제안을 모두 버렸으면 기다리지 않는다")
    fun skipsDiscarded() {
        jdbcClient.sql("update analysis_proposal set after_number = 1 where proposal_number = 2").update()
        post("1/discard")

        assertTrue(json.readTree(post("2/accept").body())["after"].isEmpty)
    }

    @Test
    @DisplayName("기다릴 작업을 직접 적으면 제안의 순서 대신 그것을 기다린다. 여럿이면 모두 기다린다")
    fun replacesOrder() {
        jdbcClient.sql("update analysis_proposal set after_number = 1 where proposal_number = 2").update()
        val again: String = json.readTree(send("/tasks", """{"repo":"octo/sample","issue":7,"scope":"auth-again"}""").body())["id"].asString()
        val other: String = json.readTree(send("/tasks", """{"repo":"octo/sample","issue":7,"scope":"other"}""").body())["id"].asString()

        val task: JsonNode = json.readTree(post("2/accept", """{"after":["$again","$other"]}""").body())
        assertEquals(setOf(again, other), task["after"].values().map { it.asString() }.toSet())
        assertEquals(listOf(200, 409, 409), listOf("[\"$other\",\"$again\"]", "\"$again\"", "\"tsk_other\"").map { post("2/accept", """{"after":$it}""").statusCode() })
        assertEquals("ACCEPTED", decisions()[1].substringBefore('|'))
    }

    private fun ask(number: Int) =
        jdbcClient.sql("insert into analysis_question (analysis_id, question_number, question, options, recommended, reason) values ('ana_1', ?, ?, '[\"가\",\"나\"]', 1, '이유')").params(number, "질문 $number").update()

    // 상태 코드와, 거절했으면 오류 코드.
    private fun answerQuestion(number: Int, body: String): String =
        send("/analyses/ana_1/questions/$number/answer", body).let { "${it.statusCode()} ${json.readTree(it.body())["code"]?.asString().orEmpty()}".trim() }

    private fun atOnce(request: (Int) -> HttpResponse<String>): List<String> {
        val start = CyclicBarrier(20)
        return Executors.newFixedThreadPool(20).use { pool -> (1..20).map { pool.submit<String> { start.await(); answer(request(it)) } }.map { it.get() } }
    }

    // "상태 코드"와 작업의 id 또는 오류 코드.
    private fun answer(response: HttpResponse<String>): String =
        json.readTree(response.body()).let { "${response.statusCode()} ${(it["code"] ?: it["id"])?.asString()}" }

    private fun analysis(): JsonNode =
        json.readTree(http.send(HttpRequest.newBuilder(uri("/analyses/ana_1")).build(), HttpResponse.BodyHandlers.ofString()).body())

    private fun decisions(): List<String> = analysis()["proposals"].values().map { proposal ->
        assertEquals(proposal["decision"].isNull, proposal["decidedAt"].isNull)
        val (decision: String?, task: String?) = listOf("decision", "taskId").map { name -> proposal[name].takeUnless { it.isNull }?.asString() }
        "$decision|$task"
    }

    private fun taskCount(): Int = jdbcClient.sql("select count(*) from task").query(Int::class.java).single()

    // 본문이 없어도 된다.
    private fun post(path: String, body: String? = null): HttpResponse<String> = send("/analyses/ana_1/proposals/$path", body)

    private fun send(path: String, body: String?): HttpResponse<String> {
        val request: HttpRequest.Builder = HttpRequest.newBuilder(uri(path))
        if (body == null) request.POST(HttpRequest.BodyPublishers.noBody()) else request.header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(body))
        return http.send(request.build(), HttpResponse.BodyHandlers.ofString())
    }

    private fun uri(path: String): URI = URI("http://127.0.0.1:$port$path")
}
