package com.ade.api

import com.ade.FakeProjectScreens
import com.ade.MySqlTestConfiguration
import com.ade.TestLogin
import com.ade.TestProjects
import com.ade.application.RegisterAgent
import com.ade.domain.GitHubUnavailableException
import com.ade.domain.Project
import com.ade.domain.ProjectState
import com.ade.domain.Viewer
import com.ade.testAgent
import com.ade.testAnalyst
import com.ade.testIssue
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.Future
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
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

// 프로젝트의 목록과 이슈, 일을 맡기는 API. 같은 key의 요청은 한 번만 접수한다.
@Tag("db")
@Import(MySqlTestConfiguration::class, TestLogin::class, TestProjects::class, FakeProjectScreens::class)
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = ["ade.mode=app"])
class ProjectWorkApiTest(
    @param:LocalServerPort private val port: Int,
    @param:Autowired private val login: TestLogin,
    @param:Autowired private val projects: TestProjects,
    @param:Autowired private val fake: FakeProjectScreens,
    @param:Autowired private val registerAgent: RegisterAgent,
    @param:Autowired private val jdbcClient: JdbcClient,
    @param:Autowired private val objectMapper: ObjectMapper,
) {
    private val http: HttpClient = HttpClient.newHttpClient()
    private lateinit var viewer: Viewer
    private lateinit var project: Project

    // 같은 DB를 쓰는 다른 테스트를 위해 끝난 뒤에도 지운다.
    @AfterEach
    fun clean() {
        listOf("submission_key", "analysis_proposal", "analysis", "pull_request", "task_prior", "task", "agent_version", "agent").forEach { jdbcClient.sql("delete from $it").update() }
    }

    @BeforeEach
    fun reset() {
        clean()
        fake.reset()
        registerAgent.execute(testAgent(resource = "claude-main"))
        registerAgent.execute(testAgent(name = "spare", resource = "claude-main"))
        registerAgent.execute(testAgent(name = "reader", resource = "claude-main", allowedTools = listOf("Read", "Bash(git diff *)")))
        registerAgent.execute(testAnalyst())
        viewer = projects.viewer()
        login.viewer = viewer
        project = projects.create(viewer)
    }

    @Test
    @DisplayName("새로 접수하면 201과 id, 화면의 주소를 주고, 같은 key로 다시 보내면 200과 같은 결과를 준다")
    fun acceptsOnce() {
        val body = """{"issueNumber":12,"scope":"auth","instruction":"고친다"}"""
        val created: HttpResponse<String> = submit("tasks", "key-1", body)
        assertEquals(201, created.statusCode(), created.body())
        val id: String = json(created)["id"].asString()
        assertEquals("""{"id":"$id","status":"QUEUED","link":"/ui/tasks/$id"}""", created.body())
        assertEquals("/tasks/$id", created.headers().firstValue("Location").orElseThrow())

        assertEquals("200 $id", describe(submit("tasks", "key-1", body)))
        // 그 작업이 끝나고 프로젝트를 멈췄어도 앞의 결과다.
        jdbcClient.sql("update task set status = 'CANCELED' where id = ?").param(id).update()
        jdbcClient.sql("update project set state = 'PAUSED' where id = ?").param(project.id.value).update()
        assertEquals("200 $id", describe(submit("tasks", "key-1", body)))
        assertEquals("409 ADE-057", describe(submit("tasks", "key-2", body)))
        assertEquals(1, count("task"))
        assertEquals(1, count("submission_key"))
    }

    @Test
    @DisplayName("같은 key에 다른 내용이면 409다. 작업과 분석, 프로젝트마다 key는 따로다")
    fun rejectsReusedKey() {
        assertEquals(201, submit("tasks", "key", """{"issueNumber":1}""").statusCode())
        listOf("""{"issueNumber":2}""", """{"issueNumber":1,"scope":"a"}""", """{"issueNumber":1,"instruction":"a"}""", """{"issueNumber":1,"agent":"spare"}""").forEach {
            assertEquals("409 ADE-071", describe(submit("tasks", "key", it)), it)
        }
        assertEquals(201, submit("analyses", "key", """{"issueNumber":1}""").statusCode())
        assertEquals("409 ADE-071", describe(submit("analyses", "key", """{"issueNumber":2}""")))
        assertEquals(201, submit("tasks", "key", """{"issueNumber":2}""", projects.create(viewer)).statusCode())
    }

    @Test
    @DisplayName("key가 달라도 진행 중인 같은 작업이 있으면 그것에 잇고, 내용이 다르면 거절한다")
    fun joinsActiveWork() {
        val id: String = json(submit("tasks", "a", """{"issueNumber":1}"""))["id"].asString()
        assertEquals("200 $id", describe(submit("tasks", "b", """{"issueNumber":1}""")))
        assertEquals("409 ADE-005", describe(submit("tasks", "c", """{"issueNumber":1,"instruction":"다르게"}""")))
        // 거절된 key는 다시 쓸 수 있다.
        assertEquals(201, submit("tasks", "c", """{"issueNumber":2}""").statusCode())
        assertEquals("200 $id", describe(submit("tasks", "b", """{"issueNumber":1}""")))
    }

    @Test
    @DisplayName("이미 맡긴 일과 겹치면 무엇인지 알리며 409다. 본 것의 id를 모두 적어 다시 보내면 접수하고, 같은 key면 그 뒤로도 앞의 결과다")
    fun requiresAcknowledgement() {
        val open: String = pullRequest(projects.insertTask(project, "PR_OPENED"), 7, "OPEN")
        val merged: String = pullRequest(projects.insertTask(project, "PR_OPENED"), 8, "MERGED")
        val analysis: String = analysis("RUNNING")
        val rejected: HttpResponse<String> = submit("tasks", "a", """{"issueNumber":1,"scope":"auth"}""")
        assertEquals("409 ADE-089", describe(rejected))
        listOf("$open:PULL_REQUEST", "PR #7", "$merged:MERGED", "PR #8", "$analysis:ANALYSIS", "acknowledged").forEach { assertTrue(it in json(rejected)["detail"].asString(), rejected.body()) }

        fun body(vararg seen: String): String = """{"issueNumber":1,"scope":"auth","acknowledged":[${seen.joinToString(",") { "\"$it\"" }}]}"""
        assertEquals("409 ADE-089", describe(submit("tasks", "a", body("$open:PULL_REQUEST", "$merged:MERGED"))))
        // 진행 중인 작업으로 보았는데 그사이 PR을 열었다.
        assertEquals("409 ADE-089", describe(submit("tasks", "a", body("$open:TASK", "$merged:MERGED", "$analysis:ANALYSIS"))))
        assertEquals(0, count("submission_key"))
        val id: String = json(submit("tasks", "a", body("$open:PULL_REQUEST", "$merged:MERGED", "$analysis:ANALYSIS")))["id"].asString()
        // 접수한 뒤에 겹치는 일이 더 생겼어도, 본 것을 다르게 적었어도 같은 요청이다.
        pullRequest(projects.insertTask(project, "PR_OPENED"), 9, "OPEN")
        assertEquals("200 $id", describe(submit("tasks", "a", """{"issueNumber":1,"scope":"auth"}""")))
        // 범위까지 같은 작업이 진행 중이면 새로 만들지 않으므로 전처럼 잇는다.
        assertEquals("200 $id", describe(submit("tasks", "b", """{"issueNumber":1,"scope":"auth"}""")))
        assertEquals(4, count("task"))
    }

    @Test
    @DisplayName("범위가 서로 다르면 겹치지 않는다. 이슈 전체와는 겹친다. 끝난 것 가운데 PR이 없거나 닫힌 것, 다른 이슈의 것, 기다릴 작업으로 고른 것은 묻지 않는다")
    fun comparesScopes() {
        val auth: String = json(submit("tasks", "a", """{"issueNumber":1,"scope":"auth"}"""))["id"].asString()
        assertEquals(201, submit("tasks", "b", """{"issueNumber":1,"scope":"web"}""").statusCode())
        assertEquals("409 ADE-089", describe(submit("tasks", "c", """{"issueNumber":1}""")))
        assertEquals(201, submit("tasks", "d", """{"issueNumber":2}""").statusCode())
        jdbcClient.sql("update task set status = 'CANCELED' where scope = 'web'").update()
        assertEquals(201, submit("tasks", "e", """{"issueNumber":1,"afterTaskId":"$auth"}""").statusCode())

        listOf("FAILED", "CANCELED", "NO_CHANGES").forEach { projects.insertTask(project, it, issue = 3) }
        pullRequest(projects.insertTask(project, "PR_OPENED", issue = 3), 10, "CLOSED")
        assertEquals(201, submit("tasks", "f", """{"issueNumber":3}""").statusCode())

        // 고치다 실패했어도 PR은 열려 있다. 제안은 저마다의 범위로 견준다.
        pullRequest(projects.insertTask(project, "FAILED", issue = 4), 11, "OPEN")
        assertEquals("409 ADE-089", describe(submit("tasks", "g", """{"issueNumber":4}""")))
        val analysis: String = analysis("SUCCEEDED", issue = 5)
        jdbcClient.sql("insert into analysis_proposal (analysis_id, proposal_number, scope, instruction, reason, evidence_files) values (?, 1, 'auth', '고친다', '이유', '[]')").param(analysis).update()
        assertEquals(201, submit("tasks", "h", """{"issueNumber":5,"scope":"web"}""").statusCode())
        assertEquals("409 ADE-089", describe(submit("tasks", "i", """{"issueNumber":5,"scope":"auth"}""")))
        jdbcClient.sql("delete from analysis_proposal").update()
        assertEquals(201, submit("tasks", "i", """{"issueNumber":5,"scope":"auth"}""").statusCode())
    }

    @Test
    @DisplayName("이슈의 댓글로 맡길 때와 같은 검사를 한다. 멈춘 작업을 기다리던 작업은 새 작업을 기다리고, 서로를 기다리게 되거나 PR을 고치는 중이면 거절한다")
    fun checksOrderLikeComments() {
        val stopped: String = json(submit("tasks", "a", """{"issueNumber":1}"""))["id"].asString()
        val waiting: String = json(submit("tasks", "b", """{"issueNumber":2,"afterTaskId":"$stopped"}"""))["id"].asString()
        jdbcClient.sql("update task set status = 'FAILED' where id = ?").param(stopped).update()

        assertEquals("409 ADE-075", describe(submit("tasks", "c", """{"issueNumber":1,"afterTaskId":"$waiting"}""")))
        val replaced: String = json(submit("tasks", "d", """{"issueNumber":1}"""))["id"].asString()
        assertEquals(replaced, jdbcClient.sql("select prior_id from task_prior where task_id = ?").param(waiting).query(String::class.java).single())

        jdbcClient.sql("update task set fix_number = 1 where id = ?").param(replaced).update()
        assertEquals("409 ADE-074", describe(submit("tasks", "e", """{"issueNumber":1}""")))
        assertEquals(3, count("task"))
    }

    @Test
    @DisplayName("여럿을 기다리게 맡긴다. 적은 차례가 달라도 같은 요청이고, 다른 프로젝트의 것이나 서로를 기다리게 되는 것이 하나라도 있으면 저장하기 전에 거절한다")
    fun waitsForSeveral() {
        fun submitAfter(issue: Int, key: String, vararg after: String): HttpResponse<String> = submit("tasks", key, """{"issueNumber":$issue,"afterTaskId":[${after.joinToString(",") { "\"$it\"" }}]}""")
        fun priorsOf(id: String): Set<String?> = jdbcClient.sql("select prior_id from task_prior where task_id = ?").param(id).query(String::class.java).list().toSet()
        fun saved(): String = listOf("task", "task_prior", "submission_key").joinToString(" ") { "$it ${count(it)}" }
        val (a: String, b: String) = (1..2).map { json(submit("tasks", "$it", """{"issueNumber":$it}"""))["id"].asString() }
        val c: String = json(submitAfter(3, "c", a, b))["id"].asString()
        assertEquals(setOf(a, b), priorsOf(c))
        assertEquals("200 $c", describe(submitAfter(3, "c", b, a)))
        assertEquals("200 $c", describe(submitAfter(3, "c2", b, a)))
        assertEquals("409 ADE-071", describe(submitAfter(3, "c", a)))
        assertEquals("409 ADE-032", describe(submitAfter(3, "c3", a)))
        val behind: String = json(submitAfter(4, "d", b, c))["id"].asString()

        val before: String = saved()
        val foreign: String = projects.insertTask(projects.create(projects.viewer()), "QUEUED")
        assertEquals("422 ADE-031", describe(submitAfter(5, "e", a, foreign)))
        jdbcClient.sql("delete from task where id = ?").param(foreign).update()
        assertEquals("400 ADE-073", describe(submit("tasks", "e", """{"issueNumber":5,"afterTaskId":["$a",null]}""")))
        // A가 멈췄다. A를 다시 맡기면 C가 새 A를 기다리는데, 새 A가 기다릴 것 가운데 하나가 C의 뒤에 있다.
        jdbcClient.sql("update task set status = 'FAILED' where id = ?").param(a).update()
        assertEquals("409 ADE-075", describe(submitAfter(1, "f", b, behind)))
        assertEquals(before, saved())
        assertEquals(setOf(a, b), priorsOf(c))

        // 멈춘 것만 바꾸고, 함께 기다리던 것은 그대로 기다린다.
        val again: String = json(submitAfter(1, "f", b))["id"].asString()
        assertEquals(setOf(again, b), priorsOf(c))
        assertEquals(setOf(b, c), priorsOf(behind))
        // 처음에 적은 대로 다시 요청해도 같은 작업이다.
        assertEquals("200 $c", describe(submitAfter(3, "c4", a, b)))
    }

    @Test
    @DisplayName("같은 key의 요청이 함께 와도 하나만 접수하고 모두 같은 결과를 받는다")
    fun acceptsOnceConcurrently() {
        listOf("tasks" to "task", "analyses" to "analysis").forEach { (path, table) ->
            repeat(3) { round ->
                val answers: List<HttpResponse<String>> = concurrently(8) { submit(path, "$path-$round", """{"issueNumber":${round + 1}}""") }
                assertEquals(1, answers.count { it.statusCode() == 201 }, answers.map { describe(it) }.toString())
                assertEquals(7, answers.count { it.statusCode() == 200 }, answers.map { describe(it) }.toString())
                assertEquals(1, answers.map { json(it)["id"].asString() }.toSet().size)
                assertEquals(round + 1, count(table))
            }
        }
    }

    @Test
    @DisplayName("겹치는 일을 똑같은 때에 맡겨도 하나만 맡는다. 겹치지 않는 것은 모두 맡는다")
    fun serializesOverlaps() {
        val bodies: List<String> = listOf(""""scope":null""", """"scope":"auth"""", """"scope":"web"""")
        repeat(20) { round ->
            val answers: List<Int> = concurrently(6) { submit("tasks", "$round-$it", """{"issueNumber":${round + 1},${bodies[it % 3]}}""").statusCode() }
            val scopes: List<String?> = jdbcClient.sql("select scope from task where issue_number = ? order by scope").param(round + 1).query(String::class.java).list()
            assertTrue(scopes == listOf("") || scopes == listOf("auth", "web"), "$round: $scopes $answers")
            assertTrue(answers.all { it in setOf(200, 201, 409) }, answers.toString())
        }
    }

    @Test
    @DisplayName("같은 key로 다른 이슈를 함께 맡기면 하나만 접수하고 나머지는 409다")
    fun rejectsDifferentPayloadConcurrently() {
        val answers: List<HttpResponse<String>> = concurrently(8) { submit("tasks", "same", """{"issueNumber":${it + 1}}""") }
        assertEquals(mapOf(201 to 1, 409 to 7), answers.groupingBy { it.statusCode() }.eachCount())
        assertEquals(1, count("task"))
    }

    @Test
    @DisplayName("key가 없거나 값이 올바르지 않으면 400, 맡을 수 없으면 422나 409다. 아무것도 접수하지 않는다")
    fun rejectsInvalidRequests() {
        listOf(null, "", " ", "a b", "x".repeat(101)).forEach { key ->
            assertEquals("400 ADE-070", describe(submit("tasks", key, """{"issueNumber":1}""")), "$key")
            assertEquals("400 ADE-070", describe(submit("analyses", key, """{"issueNumber":1}""")), "$key")
        }
        val foreignTask: String = projects.insertTask(projects.create(projects.viewer()), "QUEUED")
        listOf(
            "tasks" to """{"issueNumber":0}""" to "400 ADE-073",
            "tasks" to """{}""" to "400 ADE-073",
            "tasks" to """{"issueNumber":1,"scope":"A b"}""" to "400 ADE-073",
            "tasks" to """{"issueNumber":1,"instruction":"${"가".repeat(4001)}"}""" to "400 ADE-073",
            "tasks" to """{"issueNumber":1,"agent":"none"}""" to "422 ADE-011",
            "tasks" to """{"issueNumber":1,"agent":"analyst"}""" to "422 ADE-019",
            "tasks" to """{"issueNumber":1,"agent":"reader"}""" to "422 ADE-019",
            "tasks" to """{"issueNumber":1,"afterTaskId":"$foreignTask"}""" to "422 ADE-031",
            "tasks" to """{"issueNumber":1,"acknowledged":["${"a".repeat(37)}:TASK"]}""" to "400 ADE-073",
            "tasks" to """{"issueNumber":1,"acknowledged":[null]}""" to "400 ADE-073",
            "tasks" to """{"issueNumber":1,"repo":"octo/x"}""" to "400 ADE-900",
            "tasks" to """{""" to "400 ADE-900",
            "analyses" to """{"issueNumber":-1}""" to "400 ADE-073",
            "analyses" to """{"issueNumber":1,"agent":"kotlin-backend"}""" to "422 ADE-019",
        ).forEach { (request, expected) -> assertEquals(expected, describe(submit(request.first, "key", request.second)), request.second) }
        ProjectState.entries.filter { it != ProjectState.READY }.forEach { state ->
            val other: Project = projects.create(viewer, state)
            assertEquals("409 ADE-057", describe(submit("tasks", "key", """{"issueNumber":1}""", other)), "$state")
            assertEquals("409 ADE-057", describe(submit("analyses", "key", """{"issueNumber":1}""", other)), "$state")
        }
        assertEquals(1, count("task"))
        assertEquals(0, count("analysis"))
        assertEquals(0, count("submission_key"))
    }

    @Test
    @DisplayName("다른 사람의 프로젝트는 없는 것과 똑같이 404다. 목록에도 없다")
    fun hidesForeignProjects() {
        val foreign: Project = projects.create(projects.viewer(), name = "secret/hidden")
        listOf("prj_none", foreign.id.value).map { id ->
            listOf(get("/api/v1/projects/$id/issues"), post("/api/v1/projects/$id/tasks", "key", """{"issueNumber":1}"""), post("/api/v1/projects/$id/analyses", "key", """{"issueNumber":1}"""))
                .map { "${it.statusCode()} ${it.body()}" }.also { answers -> assertTrue(answers.all { it.startsWith("404") && "ADE-055" in it }, "$answers") }
        }.let { (missing, other) -> assertEquals(missing, other) }

        val listed: HttpResponse<String> = get("/api/v1/projects")
        assertEquals(listOf(project.id.value), json(listed).values().map { it["id"].asString() })
        assertFalse("secret" in listed.body())
    }

    @Test
    @DisplayName("이슈와 거기에 맡긴 일을 준다. GitHub에 닿지 않으면 503과 기다릴 시간이다")
    fun readsIssues() {
        fake.issues.issues[project.repository.name] = listOf(testIssue(1, "제목"), testIssue(2, association = "NONE"))
        val task: String = projects.insertTask(project, "QUEUED")
        val found: JsonNode = json(get("/api/v1/projects/${project.id.value}/issues"))
        assertEquals("1 false", "${found["page"].asInt()} ${found["hasNext"].asBoolean()}")
        val issue: JsonNode = found["issues"][0]
        assertEquals("1 제목 true $task", listOf(issue["number"].asInt(), issue["title"].asString(), issue["isTrusted"].asBoolean(), issue["tasks"][0]["id"].asString()).joinToString(" "))
        assertFalse(found["issues"][1]["isTrusted"].asBoolean())

        fake.issues.failure = GitHubUnavailableException("비밀", Duration.ofSeconds(7))
        val failed: HttpResponse<String> = get("/api/v1/projects/${project.id.value}/issues")
        assertEquals("503 ADE-067 7", "${describe(failed)} ${failed.headers().firstValue("Retry-After").orElse(null)}")
        assertFalse("비밀" in failed.body())
        fake.issues.failure = IllegalStateException("비밀")
        assertEquals("422 ADE-072", describe(get("/api/v1/projects/${project.id.value}/issues")))
    }

    private fun pullRequest(taskId: String, number: Int, state: String): String {
        jdbcClient.sql("insert into pull_request (task_id, pr_number, state, person_commits, opened_at, ended_at) values (:id, :number, :state, 0, now(6), if(:state = 'OPEN', null, now(6)))").param("id", taskId).param("number", number).param("state", state).update()
        return taskId
    }

    private fun analysis(status: String, issue: Int = 1): String {
        val id = "ana_$issue"
        jdbcClient.sql("insert into analysis (id, repo, project_id, issue_number, agent_name, status, created_at) values (?, ?, ?, ?, 'analyst', ?, now(6))").params(id, project.repository.name, project.id.value, issue, status).update()
        return id
    }

    private fun <T> concurrently(size: Int, action: (Int) -> T): List<T> {
        val executor: ExecutorService = Executors.newFixedThreadPool(size)
        val start = CountDownLatch(1)
        val answers: List<Future<T>> = List(size) { number ->
            executor.submit<T> {
                start.await()
                action(number)
            }
        }
        start.countDown()
        return executor.use { answers.map { it.get() } }
    }

    private fun submit(path: String, key: String?, body: String, to: Project = project): HttpResponse<String> = post("/api/v1/projects/${to.id.value}/$path", key, body)

    private fun post(path: String, key: String?, body: String): HttpResponse<String> = send(
        HttpRequest.newBuilder(URI("http://127.0.0.1:$port$path")).header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(body)).apply { if (key != null) header("Idempotency-Key", key) },
    )

    private fun get(path: String): HttpResponse<String> = send(HttpRequest.newBuilder(URI("http://127.0.0.1:$port$path")))

    private fun send(request: HttpRequest.Builder): HttpResponse<String> = http.send(request.build(), HttpResponse.BodyHandlers.ofString())

    private fun json(response: HttpResponse<String>): JsonNode = objectMapper.readTree(response.body())

    // 상태 코드와, 접수한 것의 id나 오류 코드.
    private fun describe(response: HttpResponse<String>): String = json(response).let { "${response.statusCode()} ${(it["code"] ?: it["id"])?.asString()}" }

    // 접수한 작업과 분석에는 아직 프로젝트의 id가 없을 수 있어 모두 센다. 앞의 것은 테스트마다 지운다.
    private fun count(table: String): Int = jdbcClient.sql("select count(*) from $table").query(Int::class.java).single()
}
