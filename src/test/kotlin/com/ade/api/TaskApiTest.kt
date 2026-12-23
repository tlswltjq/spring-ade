package com.ade.api

import com.ade.MySqlTestConfiguration
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.util.concurrent.Callable
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.Future
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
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

// 실제 포트에 서버를 띄우고 HTTP로 두드린다. 메서드 이름은 ASCII로 둔다(AdeApplicationTest와 같은 이유).
@Tag("db")
@Import(MySqlTestConfiguration::class)
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class TaskApiTest(
    @param:LocalServerPort private val port: Int,
    @param:Autowired private val jdbcClient: JdbcClient,
) {
    private val http: HttpClient = HttpClient.newHttpClient()
    private val json = ObjectMapper()

    @BeforeEach
    fun clean() {
        jdbcClient.sql("delete from task").update()
    }

    @Test
    @DisplayName("접수하면 201과 QUEUED 작업을 돌려주고, 그 id로 조회된다")
    fun submitsTask() {
        val response: HttpResponse<String> = post("""{"repo":"octo/sample","issue":535}""")

        assertEquals(201, response.statusCode())
        val body: JsonNode = json.readTree(response.body())
        val id: String = body.get("id").asString()
        assertTrue(id.startsWith("tsk_"))
        assertEquals("/tasks/$id", response.headers().firstValue("Location").orElse(null))
        assertEquals("octo/sample", body.get("repo").asString())
        assertEquals(535, body.get("issue").asInt())
        assertTrue(body.get("scope").isNull)
        assertTrue(body.get("instruction").isNull)
        assertEquals("develop", body.get("baseBranch").asString())
        assertEquals("QUEUED", body.get("status").asString())
        assertTrue(body.get("failureReason").isNull)
        assertTrue(body.get("prUrl").isNull)

        val found: HttpResponse<String> = get("/tasks/$id")
        assertEquals(200, found.statusCode())
        assertEquals(body, json.readTree(found.body()))
    }

    @Test
    @DisplayName("진행 중인 작업이 있는 이슈를 다시 접수하면 200과 그 작업을 돌려주고 행은 하나다")
    fun returnsActiveTaskOnResubmit() {
        val first: JsonNode = json.readTree(post("""{"repo":"octo/sample","issue":1}""").body())

        for (status: String in listOf("QUEUED", "RUNNING", "PUSHED")) {
            jdbcClient.sql("update task set status = ?").param(status).update()
            val again: HttpResponse<String> = post("""{"repo":"octo/sample","issue":1}""")
            assertEquals(200, again.statusCode())
            assertEquals(first.get("id"), json.readTree(again.body()).get("id"))
        }
        assertEquals(1, count())
    }

    @Test
    @DisplayName("끝난 작업(FAILED, PR_OPENED, NO_CHANGES)만 있는 이슈는 새 작업으로 접수된다")
    fun submitsNewTaskAfterFinished() {
        val first: JsonNode = json.readTree(post("""{"repo":"octo/sample","issue":1}""").body())
        jdbcClient.sql("update task set status = 'FAILED', failure_reason = 'x'").update()

        val second: HttpResponse<String> = post("""{"repo":"octo/sample","issue":1}""")
        assertEquals(201, second.statusCode())
        assertNotEquals(first.get("id"), json.readTree(second.body()).get("id"))
        for (status: String in listOf("PR_OPENED", "NO_CHANGES")) {
            jdbcClient.sql("update task set status = ? where status = 'QUEUED'").param(status).update()
            assertEquals(201, post("""{"repo":"octo/sample","issue":1}""").statusCode())
        }
        assertEquals(4, count())
    }

    @Test
    @DisplayName("다른 이슈는 따로 접수된다")
    fun submitsOtherIssueSeparately() {
        assertEquals(201, post("""{"repo":"octo/sample","issue":1}""").statusCode())
        assertEquals(201, post("""{"repo":"octo/sample","issue":2}""").statusCode())
        assertEquals(2, count())
    }

    @Test
    @DisplayName("같은 이슈라도 범위가 다르면 따로 접수되고, 범위와 지시가 그대로 조회된다")
    fun submitsOtherScopeSeparately() {
        assertEquals(201, post("""{"repo":"octo/sample","issue":1}""").statusCode())
        assertEquals(201, post("""{"repo":"octo/sample","issue":1,"scope":"order"}""").statusCode())
        val auth: HttpResponse<String> = post("""{"repo":"octo/sample","issue":1,"scope":"auth","instruction":"auth만 고친다"}""")
        assertEquals(201, auth.statusCode())
        assertEquals(3, count())

        val found: JsonNode = json.readTree(get("/tasks/${json.readTree(auth.body()).get("id").asString()}").body())
        assertEquals("auth", found.get("scope").asString())
        assertEquals("auth만 고친다", found.get("instruction").asString())
    }

    @Test
    @DisplayName("같은 범위를 같은 지시로 다시 접수하면 그 작업을 돌려주고, 지시가 다르면 409 ADE-005다")
    fun rejectsOtherInstructionForActiveScope() {
        val first: String = """{"repo":"octo/sample","issue":1,"scope":"auth","instruction":"A"}"""
        val id: String = json.readTree(post(first).body()).get("id").asString()

        val same: HttpResponse<String> = post(first)
        assertEquals(200, same.statusCode())
        assertEquals(id, json.readTree(same.body()).get("id").asString())
        assertProblem(post("""{"repo":"octo/sample","issue":1,"scope":"auth","instruction":"B"}"""), 409, "ADE-005")
        assertProblem(post("""{"repo":"octo/sample","issue":1,"scope":"auth"}"""), 409, "ADE-005")
        assertEquals(1, count())

        // 그 작업이 끝나면 다른 지시로 맡길 수 있다.
        jdbcClient.sql("update task set status = 'NO_CHANGES'").update()
        assertEquals(201, post("""{"repo":"octo/sample","issue":1,"scope":"auth","instruction":"B"}""").statusCode())
    }

    @Test
    @DisplayName("같은 이슈와 범위를 동시에 접수해도 작업은 하나이고 모두 그 작업을 받는다")
    fun createsOneTaskForConcurrentSubmits() {
        val threads = 8
        val pool: ExecutorService = Executors.newFixedThreadPool(threads)
        try {
            val barrier = CyclicBarrier(threads)
            val futures: List<Future<HttpResponse<String>>> = (1..threads).map {
                pool.submit(Callable {
                    barrier.await()
                    post("""{"repo":"octo/sample","issue":7,"scope":"auth"}""")
                })
            }
            val responses: List<HttpResponse<String>> = futures.map { it.get() }

            assertEquals(1, responses.count { it.statusCode() == 201 })
            assertEquals(threads - 1, responses.count { it.statusCode() == 200 })
            assertEquals(1, responses.map { json.readTree(it.body()).get("id").asString() }.toSet().size)
            assertEquals(1, count())
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    @DisplayName("설정에 없는 저장소는 422 ADE-002로 거절하고 저장하지 않는다")
    fun rejectsRepositoryNotAllowed() {
        // 대소문자가 다른 이름도 설정에 없는 저장소다.
        for (repo: String in listOf("octo/other", "Octo/sample")) {
            val response: HttpResponse<String> = post("""{"repo":"$repo","issue":1}""")
            assertProblem(response, 422, "ADE-002")
        }
        assertEquals(0, count())
    }

    @Test
    @DisplayName("repo, issue, scope, instruction이 올바르지 않으면 400 ADE-001이다")
    fun rejectsInvalidRequest() {
        val bodies: List<String> = listOf(
            """{"issue":1}""",
            """{"repo":"octo/sample"}""",
            """{"repo":"octo","issue":1}""",
            """{"repo":"octo/sample/x","issue":1}""",
            """{"repo":"octo/sample","issue":0}""",
            """{"repo":"octo/sample","issue":-3}""",
            """{"repo":"octo/sample","issue":1,"scope":""}""",
            """{"repo":"octo/sample","issue":1,"scope":"Auth"}""",
            """{"repo":"octo/sample","issue":1,"scope":"auth/order"}""",
            """{"repo":"octo/sample","issue":1,"scope":"${"a".repeat(51)}"}""",
            """{"repo":"octo/sample","issue":1,"instruction":" "}""",
            """{"repo":"octo/sample","issue":1,"instruction":"${"가".repeat(4001)}"}""",
        )
        for (body: String in bodies) {
            assertProblem(post(body), 400, "ADE-001")
        }
        assertEquals(0, count())
    }

    @Test
    @DisplayName("scope 50자와 instruction 4000자까지 접수된다")
    fun acceptsLongestValues() {
        val scope: String = "a".repeat(50)
        val instruction: String = "가".repeat(4000)

        val response: HttpResponse<String> =
            post("""{"repo":"octo/sample","issue":1,"scope":"$scope","instruction":"$instruction"}""")

        assertEquals(201, response.statusCode())
        val found: JsonNode = json.readTree(get("/tasks/${json.readTree(response.body()).get("id").asString()}").body())
        assertEquals(scope, found.get("scope").asString())
        assertEquals(instruction, found.get("instruction").asString())
    }

    @Test
    @DisplayName("본문이 JSON이 아니면 400 ADE-900이다")
    fun rejectsBrokenBody() {
        assertProblem(post("{"), 400, "ADE-900")
    }

    @Test
    @DisplayName("없는 작업을 조회하면 404 ADE-003이다")
    fun respondsNotFoundForUnknownTask() {
        assertProblem(get("/tasks/tsk_none"), 404, "ADE-003")
    }

    private fun assertProblem(response: HttpResponse<String>, status: Int, code: String) {
        assertEquals(status, response.statusCode())
        assertEquals("application/problem+json", response.headers().firstValue("Content-Type").orElse(null))
        assertEquals(code, json.readTree(response.body()).get("code").asString())
    }

    private fun count(): Int = jdbcClient.sql("select count(*) from task").query(Int::class.java).single()

    private fun post(body: String): HttpResponse<String> = http.send(
        HttpRequest.newBuilder(URI("http://127.0.0.1:$port/tasks"))
            .header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(body))
            .build(),
        HttpResponse.BodyHandlers.ofString(),
    )

    private fun get(path: String): HttpResponse<String> = http.send(
        HttpRequest.newBuilder(URI("http://127.0.0.1:$port$path")).GET().build(),
        HttpResponse.BodyHandlers.ofString(),
    )
}
