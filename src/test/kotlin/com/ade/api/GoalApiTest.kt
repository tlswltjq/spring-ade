package com.ade.api

import com.ade.FakeGoalConfiguration
import com.ade.MySqlTestConfiguration
import com.ade.TestGoals
import com.ade.TestLogin
import com.ade.TestProjects
import com.ade.domain.Goal
import com.ade.domain.Project
import com.ade.domain.Viewer
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.util.concurrent.ExecutorService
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

// 지시 하나를 맡기고, 보고, 멈추는 API.
@Tag("db")
@Import(MySqlTestConfiguration::class, TestLogin::class, TestProjects::class, TestGoals::class, FakeGoalConfiguration::class)
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = ["ade.mode=app"])
class GoalApiTest(
    @param:LocalServerPort private val port: Int,
    @param:Autowired private val login: TestLogin,
    @param:Autowired private val projects: TestProjects,
    @param:Autowired private val goals: TestGoals,
    @param:Autowired private val fakes: FakeGoalConfiguration,
    @param:Autowired private val jdbcClient: JdbcClient,
    @param:Autowired private val objectMapper: ObjectMapper,
) {
    private val http: HttpClient = HttpClient.newHttpClient()
    private val viewer: Viewer = projects.viewer()
    private lateinit var project: Project

    @AfterEach
    fun clean() {
        goals.clean()
        listOf("submission_key", "pull_request", "task_prior", "task").forEach { jdbcClient.sql("delete from $it").update() }
    }

    @BeforeEach
    fun reset() {
        clean()
        fakes.reset()
        login.viewer = viewer
        project = projects.create(viewer)
    }

    @Test
    @DisplayName("같은 key로 다시 보내면 새로 시작하지 않고 앞의 것을 준다. 함께 보내도 하나다")
    fun startsOnce() {
        val created: HttpResponse<String> = start("key-1", """{"instruction":" 로그인을 고친다 "}""")
        assertEquals(201, created.statusCode(), created.body())
        val id: String = json(created)["id"].asString()
        assertEquals("/api/v1/projects/${project.id.value}/goals/$id", created.headers().firstValue("Location").orElseThrow())
        assertEquals(listOf("로그인을 고친다", "ACTIVE", "0", "5", "30.0"), listOf("instruction", "status", "round", "maxRounds", "budgetUsd").map { json(created)[it].asString() })

        assertEquals("200 $id", describe(start("key-1", """{"instruction":" 로그인을 고친다 "}""")))
        assertEquals("409 ADE-071", describe(start("key-1", """{"instruction":"다른 것"}""")))
        jdbcClient.sql("update project set state = 'PAUSED' where id = ?").param(project.id.value).update()
        assertEquals("200 $id", describe(start("key-1", """{"instruction":" 로그인을 고친다 "}""")))
        assertEquals("409 ADE-057", describe(start("key-2", """{"instruction":"다른 것"}""")))
        jdbcClient.sql("update project set state = 'READY' where id = ?").param(project.id.value).update()

        val threads: ExecutorService = Executors.newFixedThreadPool(4)
        val answers: List<String> = List(8) { threads.submit<String> { json(start("key-3", """{"instruction":"함께"}"""))["id"].asString() } }.map { it.get() }
        threads.shutdown()
        assertEquals(1, answers.toSet().size)
        assertEquals(2, count("goal"))
    }

    @Test
    @DisplayName("지시가 없거나 너무 길거나 key가 없으면 거절하고 아무것도 남기지 않는다")
    fun rejectsInvalid() {
        listOf("{}", """{"instruction":"  "}""", """{"instruction":"${"가".repeat(4001)}"}""").forEach { assertEquals("400 ADE-083", describe(start("key", it))) }
        assertEquals("400 ADE-070", describe(start(null, """{"instruction":"고친다"}""")))
        assertEquals(0, count("goal") + count("submission_key"))
    }

    @Test
    @DisplayName("나눈 이슈를 보여 주고 멈춘다. 남의 것과 다른 프로젝트의 것은 없는 것과 같다")
    fun showsAndCancels() {
        val goal: Goal = goals.create(viewer, project, requirements = listOf("이유를 보여 준다"))
        goals.addIssue(goal, number = 1)
        goals.addIssue(goal, number = 2, after = 1, issueNumber = null)
        val path = "/api/v1/projects/${project.id.value}/goals"
        val shown: JsonNode = json(get("$path/${goal.id.value}"))
        assertEquals("http://127.0.0.1:1/${project.repository.name}/issues/100", shown["issueUrl"].asString())
        assertEquals(listOf("TODO http://127.0.0.1:1/${project.repository.name}/issues/101", "TODO null"), shown["issues"].toList().map { "${it["state"].asString()} ${it["issueUrl"].takeIf { url -> !url.isNull }?.asString()}" })
        assertEquals(listOf(goal.id.value), json(get(path)).toList().map { it["id"].asString() })

        val other = "/api/v1/projects/${projects.create(viewer).id.value}/goals/${goal.id.value}"
        assertEquals("404 ADE-081", describe(get(other)))
        assertEquals("404 ADE-081", describe(post("$other/cancel", null, "")))
        assertEquals("404 ADE-081", describe(get("$path/gol_none")))
        login.viewer = projects.viewer()
        assertEquals(listOf("404 ADE-055", "404 ADE-055", "404 ADE-055", "404 ADE-055"), listOf(describe(get("$path/${goal.id.value}")), describe(get(path)), describe(post("$path/${goal.id.value}/cancel", null, "")), describe(start("key", """{"instruction":"고친다"}"""))))
        login.viewer = viewer

        assertEquals("STOPPED", json(post("$path/${goal.id.value}/cancel", null, ""))["status"].asString())
        assertEquals("STOPPED", json(post("$path/${goal.id.value}/cancel", null, ""))["status"].asString())
        jdbcClient.sql("update goal set status = 'DONE'").update()
        assertEquals("409 ADE-082", describe(post("$path/${goal.id.value}/cancel", null, "")))
    }

    private fun start(key: String?, body: String): HttpResponse<String> = post("/api/v1/projects/${project.id.value}/goals", key, body)

    private fun post(path: String, key: String?, body: String): HttpResponse<String> = send(
        HttpRequest.newBuilder(URI("http://127.0.0.1:$port$path")).header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(body)).apply { if (key != null) header("Idempotency-Key", key) },
    )

    private fun get(path: String): HttpResponse<String> = send(HttpRequest.newBuilder(URI("http://127.0.0.1:$port$path")))

    private fun send(request: HttpRequest.Builder): HttpResponse<String> = http.send(request.build(), HttpResponse.BodyHandlers.ofString())

    private fun json(response: HttpResponse<String>): JsonNode = objectMapper.readTree(response.body())

    // 상태 코드와, 시작한 것의 id나 오류 코드.
    private fun describe(response: HttpResponse<String>): String = json(response).let { "${response.statusCode()} ${(it["code"] ?: it["id"])?.asString()}" }

    private fun count(table: String): Int = jdbcClient.sql("select count(*) from $table").query(Int::class.java).single()
}
