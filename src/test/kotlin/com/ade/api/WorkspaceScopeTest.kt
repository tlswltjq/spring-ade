package com.ade.api

import com.ade.MySqlTestConfiguration
import com.ade.TestLogin
import com.ade.TestProjects
import com.ade.application.GetAnalysisBoard
import com.ade.application.GetTask
import com.ade.application.GetTaskBoard
import com.ade.application.RegisterAgent
import com.ade.domain.AnalysisFilter
import com.ade.domain.LoginExpiredException
import com.ade.domain.Project
import com.ade.domain.TaskBoard
import com.ade.domain.TaskFilter
import com.ade.domain.TaskId
import com.ade.domain.Viewer
import com.ade.testAgent
import com.ade.testAnalyst
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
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

// 두 사람의 프로젝트가 서로에게 보이지 않는지 HTTP로 본다. 로그인은 가짜다.
@Tag("db")
@Import(MySqlTestConfiguration::class, TestProjects::class, TestLogin::class)
@SpringBootTest(properties = ["ade.mode=app", "ade.app.operator-id=7"], webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class WorkspaceScopeTest(
    @param:LocalServerPort private val port: Int,
    @param:Autowired private val testProjects: TestProjects,
    @param:Autowired private val testLogin: TestLogin,
    @param:Autowired private val registerAgent: RegisterAgent,
    @param:Autowired private val getTask: GetTask,
    @param:Autowired private val getTaskBoard: GetTaskBoard,
    @param:Autowired private val getAnalysisBoard: GetAnalysisBoard,
    @param:Autowired private val jdbcClient: JdbcClient,
) {
    private val http: HttpClient = HttpClient.newHttpClient()
    private val mine: Viewer = testProjects.viewer()
    private val other: Viewer = testProjects.viewer()

    @BeforeEach
    fun clean() {
        listOf("inquiry", "analysis_question", "analysis_proposal", "analysis", "reply", "task_prior", "task").forEach { jdbcClient.sql("delete from $it").update() }
        registerAgent.execute(testAgent())
        registerAgent.execute(testAnalyst())
        testLogin.viewer = mine
    }

    @Test
    @DisplayName("남의 작업은 없는 작업과 똑같이 답하고 바꾸지 않는다")
    fun hidesTasks() {
        val foreign: Project = testProjects.create(other)
        val queued: String = testProjects.insertTask(foreign, "QUEUED", issue = 1)
        val failed: String = testProjects.insertTask(foreign, "FAILED", issue = 2)

        assertSameAsMissing("GET", queued) { "/tasks/$it" }
        assertSameAsMissing("GET", queued) { "/tasks/$it/handoff" }
        assertSameAsMissing("GET", queued) { "/ui/tasks/$it" }
        assertSameAsMissing("GET", queued) { "/ui/tasks/$it/conflict" }
        assertSameAsMissing("POST", queued) { "/tasks/$it/cancel" }
        assertSameAsMissing("POST", queued) { "/ui/tasks/$it/cancel" }
        assertSameAsMissing("POST", failed) { "/tasks/$it/retry" }
        assertSameAsMissing("POST", failed) { "/ui/tasks/$it/retry" }
        assertSameAsMissing("POST", failed) { "/tasks/$it/accept" }
        assertSameAsMissing("POST", failed) { "/ui/tasks/$it/accept" }
        assertEquals(listOf("QUEUED", "FAILED"), rows("select status from task order by issue_number"))

        testLogin.viewer = other
        assertEquals(200, send("GET", "/tasks/$queued").statusCode())
        assertEquals(200, send("GET", "/tasks/$queued/handoff").statusCode())
        assertEquals(200, send("POST", "/tasks/$queued/cancel").statusCode())
        assertEquals(200, send("POST", "/tasks/$failed/retry").statusCode())
    }

    @Test
    @DisplayName("남의 분석과 그 질문, 제안도 없는 것과 똑같이 답하고 바꾸지 않는다")
    fun hidesAnalyses() {
        insertAnalysis("ana_foreign", testProjects.create(other))

        listOf("/analyses", "/ui/analyses").forEach { path ->
            assertSameAsMissing("GET", "ana_foreign", missing = "ana_none") { "$path/$it" }
            assertSameAsMissing("POST", "ana_foreign", missing = "ana_none") { "$path/$it/cancel" }
            assertSameAsMissing("POST", "ana_foreign", missing = "ana_none") { "$path/$it/proposals/1/accept" }
            assertSameAsMissing("POST", "ana_foreign", missing = "ana_none") { "$path/$it/proposals/1/discard" }
        }
        assertSameAsMissing("POST", "ana_foreign", missing = "ana_none", body = """{"option":1}""") { "/analyses/$it/questions/1/answer" }
        assertEquals(listOf("SUCCEEDED"), rows("select status from analysis"))
        assertEquals(emptyList<String>(), rows("select decision from analysis_proposal") + rows("select answer from analysis_question"))

        testLogin.viewer = other
        assertEquals(200, send("GET", "/analyses/ana_foreign").statusCode())
        assertEquals(200, send("GET", "/ui/analyses/ana_foreign").statusCode())
        assertEquals(200, send("POST", "/analyses/ana_foreign/questions/1/answer", """{"option":1}""").statusCode())
        assertEquals(201, send("POST", "/analyses/ana_foreign/proposals/1/accept").statusCode())
        assertEquals(listOf(rows("select id from project where workspace_id = '${other.workspaceId.value}' and state = 'READY'").first()), rows("select project_id from task"))
    }

    @Test
    @DisplayName("남의 작업이 물은 것은 없는 질문과 똑같이 답하고, 목록에도 없고, 답을 받지 않는다. 자기 것에 답하면 GitHub의 이름이 남는다")
    fun hidesInquiries() {
        val foreign: String = testProjects.insertTask(testProjects.create(other), "ASKED")
        jdbcClient.sql(
            "insert into inquiry (id, subject_kind, subject_id, repo, project_id, issue_number, question, options, status, asked_at) " +
                "select 900000001, 'TASK', id, repo, project_id, 1, '무엇', '[\"가\", \"나\"]', 'OPEN', now(6) from task where id = ?",
        ).param(foreign).update()
        val id: String = rows("select id from inquiry").single()

        assertEquals("[]", send("GET", "/inquiries").body())
        listOf("/inquiries", "/ui/inquiries").forEach { path -> assertSameAsMissing("GET", id, missing = "999999999") { "$path/$it" } }
        assertSameAsMissing("POST", id, missing = "999999999", body = """{"option":1}""") { "/inquiries/$it/answer" }
        assertSameAsMissing("POST", id, missing = "999999999") { "/ui/inquiries/$it/answer?option=1" }
        assertEquals(listOf("OPEN ASKED"), rows("select concat(inquiry.status, ' ', task.status) from inquiry join task on task.id = subject_id"))

        testLogin.viewer = other
        assertTrue("\"label\":\"Q$id\"" in send("GET", "/inquiries").body())
        val answered: HttpResponse<String> = send("POST", "/inquiries/$id/answer", """{"option":1}""")
        assertEquals(200, answered.statusCode())
        assertTrue("\"answeredBy\":\"${other.login}\"" in answered.body(), answered.body())
        assertEquals(listOf("QUEUED"), rows("select status from task"))
    }

    @Test
    @DisplayName("목록과 수, 저장소의 이름, 분석의 요약에 남의 것이 들지 않는다. 저장소는 지금의 이름으로 보인다")
    fun countsOwn() {
        val own: Project = testProjects.create(mine, name = "octo/old-name")
        val task: String = testProjects.insertTask(own, "QUEUED", issue = 1)
        testProjects.insertTask(own, "FAILED", issue = 2)
        jdbcClient.sql("update github_repository set full_name = 'octo/new-name' where id = ?").param(own.repository.id).update()
        val foreign: Project = testProjects.create(other, name = "octo/foreign")
        testProjects.insertTask(foreign, "QUEUED", issue = 3)
        insertAnalysis("ana_foreign", foreign)

        val board: TaskBoard = getTaskBoard.execute(mine, TaskFilter(repo = null, stage = null, page = 0))
        assertEquals(setOf("1", "2"), board.tasks.map { it.task.issueNumber.toString() }.toSet())
        assertEquals(setOf("octo/new-name WAITING 1", "octo/new-name FAILED 1"), board.counts.map { "${it.repo} ${it.stage} ${it.count}" }.toSet())
        assertTrue("octo/new-name" in board.repos && "octo/foreign" !in board.repos, board.repos.toString())
        assertEquals(2, getTaskBoard.execute(mine, TaskFilter("octo/new-name", stage = null, page = 0)).tasks.size)
        assertEquals(0, getTaskBoard.execute(mine, TaskFilter("octo/foreign", stage = null, page = 0)).tasks.size)
        assertFalse("octo/foreign" in send("GET", "/ui/tasks").body())
        assertEquals(task, getTask.execute(TaskId(task), mine).history.task.id.value)

        assertEquals("[]", send("GET", "/analyses/summary").body())
        assertFalse("ana_foreign" in send("GET", "/ui/analyses").body())
        assertEquals(listOf(0, 1), listOf(mine, other).map { getAnalysisBoard.execute(it, AnalysisFilter(undecidedOnly = false, page = 0)).undecided })
        testLogin.viewer = other
        assertTrue("ana_foreign" in send("GET", "/ui/analyses").body())
        assertTrue("analyst" in send("GET", "/analyses/summary").body())
    }

    @Test
    @DisplayName("옮기지 않은 기록은 볼 수만 있다. 저장소의 이름으로는 맡기지 못한다")
    fun showsOldRecords() {
        jdbcClient.sql("insert into task (id, repo, issue_number, base_branch, status, created_at, updated_at) values ('tsk_old', 'octo/sample', 1, 'main', 'QUEUED', now(6), now(6))").update()

        assertEquals(200, send("GET", "/tasks/tsk_old").statusCode())
        assertEquals("""NOT_MIGRATED""", Regex("\"project\":\"(\\w+)\"").find(send("GET", "/tasks/tsk_old").body())?.groupValues?.get(1))
        assertTrue("옮기지 않은 기록" in send("GET", "/ui/tasks/tsk_old").body())
        val refused: HttpResponse<String> = send("POST", "/tasks/tsk_old/cancel")
        assertEquals(409, refused.statusCode())
        assertTrue("ADE-041" in refused.body(), refused.body())
        assertEquals(listOf("QUEUED"), rows("select status from task"))

        assertEquals(422, send("POST", "/tasks", """{"repo":"octo/sample","issue":2}""").statusCode())
        assertEquals(422, send("POST", "/analyses", """{"repo":"octo/sample","issue":2,"agent":"analyst"}""").statusCode())
    }

    @Test
    @DisplayName("누가 보는지 모르면 모두 보여 주지 않고 거절한다")
    fun rejectsUnknownViewer() {
        val task: String = testProjects.insertTask(testProjects.create(mine), "QUEUED")
        assertThrows(LoginExpiredException::class.java) { getTask.execute(TaskId(task)) }
        assertThrows(LoginExpiredException::class.java) { getTaskBoard.execute(viewer = null, TaskFilter(repo = null, stage = null, page = 0)) }
    }

    private fun insertAnalysis(id: String, project: Project) {
        jdbcClient.sql(
            """
            insert into analysis (id, repo, project_id, revision_id, issue_number, agent_name, agent_version, model, status, created_at, started_at, finished_at)
            values (?, ?, ?, ?, 1, 'analyst', 1, 'claude-opus-5-6', 'SUCCEEDED', now(6), now(6), now(6))
            """,
        ).params(id, project.repository.name, project.id.value, checkNotNull(project.activeRevisionId).value).update()
        jdbcClient.sql("insert into analysis_proposal (analysis_id, proposal_number, scope, instruction, reason, evidence_files) values (?, 1, 'one', '고친다', '이유', '[]')").param(id).update()
        jdbcClient.sql("insert into analysis_question (analysis_id, question_number, question, options, recommended, reason) values (?, 1, '무엇', '[\"가\", \"나\"]', 1, '이유')").param(id).update()
    }

    private fun assertSameAsMissing(method: String, foreign: String, missing: String = "tsk_none", body: String? = null, path: (String) -> String) {
        val expected: HttpResponse<String> = send(method, path(missing), body)
        val actual: HttpResponse<String> = send(method, path(foreign), body)
        assertEquals(404, actual.statusCode(), path(foreign))
        assertEquals(expected.statusCode() to expected.body().replace(missing, "id"), actual.statusCode() to actual.body().replace(foreign, "id"))
    }

    private fun send(method: String, path: String, body: String? = null): HttpResponse<String> {
        val publisher: HttpRequest.BodyPublisher = body?.let { HttpRequest.BodyPublishers.ofString(it) } ?: HttpRequest.BodyPublishers.noBody()
        val request: HttpRequest.Builder = HttpRequest.newBuilder(URI("http://localhost:$port$path")).method(method, publisher)
        if (body != null) request.header("Content-Type", "application/json")
        return http.send(request.build(), HttpResponse.BodyHandlers.ofString())
    }

    private fun rows(sql: String): List<String> = jdbcClient.sql(sql).query(String::class.java).list().filterNotNull()
}
