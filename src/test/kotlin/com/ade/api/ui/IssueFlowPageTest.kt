package com.ade.api.ui

import com.ade.FakeProjectScreens
import com.ade.MySqlTestConfiguration
import com.ade.TestLogin
import com.ade.TestProjects
import com.ade.application.RegisterAgent
import com.ade.domain.Project
import com.ade.domain.ProjectState
import com.ade.domain.Viewer
import com.ade.testAgent
import com.ade.testCodex
import java.net.URI
import java.net.http.HttpRequest
import java.time.LocalDateTime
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

// 프로젝트의 "이슈 자동 처리" 화면. 서버는 ProjectPageTest와 함께 쓴다.
@Tag("db")
@Import(MySqlTestConfiguration::class, TestLogin::class, TestProjects::class, FakeProjectScreens::class)
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = ["ade.mode=app", "ade.github.git-url=https://github.com"])
class IssueFlowPageTest(
    @param:LocalServerPort private val port: Int,
    @param:Autowired private val login: TestLogin,
    @param:Autowired private val projects: TestProjects,
    @param:Autowired private val fake: FakeProjectScreens,
    @param:Autowired private val registerAgent: RegisterAgent,
    @param:Autowired private val jdbcClient: JdbcClient,
) {
    private val client = PageClient(port)
    private lateinit var viewer: Viewer

    @AfterEach
    fun clean() {
        listOf("inquiry", "issue_assignment", "issue_triage", "project_issue_flow", "issue_title", "agent_version", "agent").forEach { jdbcClient.sql("delete from $it").update() }
    }

    @BeforeEach
    fun reset() {
        fake.reset()
        clean()
        viewer = projects.viewer()
        login.viewer = viewer
    }

    @Test
    @DisplayName("처음에는 사용하지 않는다. 켜면 그때부터 등록한 이슈만 분류하고, 켜 둔 채 다시 저장해도 기준 시각은 그대로다. 끄면 기준 시각을 지운다")
    fun choosesMode() {
        registerAgent.execute(testAgent())
        val project: Project = projects.create(viewer)
        val url: String = urlOf(project)
        val off: Page = client.get(url)
        assertEquals(url, off.href("tab-triage"))
        assertEquals("OFF", mode(off))
        assertTrue("새 이슈를 분류하지 않습니다." in off.lines && "분류한 이슈가 없습니다. 위에서 '분류만'을 선택하고" in off.text && "최근 24시간 0/30개" in off.text, off.text)
        assertFalse("id=\"obstacle\"" in off.html)

        val before: LocalDateTime = databaseNow()
        assertEquals(url, choose(off, "TRIAGE").location())
        val since: LocalDateTime = checkNotNull(sinceOf(project))
        assertTrue(since in before..databaseNow(), "$before $since")
        val on: Page = client.get(url)
        assertEquals("TRIAGE", mode(on))
        assertTrue("이후에 등록된 이슈를 분류합니다." in on.text && "1분마다 새 이슈를 확인하고" in on.text, on.text)

        assertEquals(url, choose(on, "TRIAGE").location())
        assertEquals(since, sinceOf(project))
        // 작은 이슈까지 맡겼다가 분류만 하도록 바꿔도 그사이 등록한 이슈를 빠뜨리지 않는다.
        jdbcClient.sql("update project_issue_flow set mode = 'AUTO' where project_id = ?").param(project.id.value).update()
        assertEquals("AUTO", mode(client.get(url)))
        assertEquals(url, choose(client.get(url), "TRIAGE").location())
        assertEquals(since, sinceOf(project))

        assertEquals(url, choose(client.get(url), "OFF").location())
        assertEquals("OFF", mode(client.get(url)))
        assertEquals(null, sinceOf(project))
        assertEquals(url, choose(client.get(url), "TRIAGE").location())
        assertTrue(checkNotNull(sinceOf(project)) > since)
        assertEquals(
            listOf("OFF -> TRIAGE", "TRIAGE -> TRIAGE", "AUTO -> TRIAGE", "TRIAGE -> OFF", "OFF -> TRIAGE"),
            jdbcClient.sql("select detail from project_audit where project_id = ? and action = 'ISSUE_FLOW' and user_id = ? order by id").params(project.id.value, viewer.userId.value).query(String::class.java).list(),
        )
    }

    @Test
    @DisplayName("Claude Code로 실행하는 에이전트가 없으면 이유와 해결할 곳을 보여 주고 켜지 않는다. 이미 켜져 있으면 끌 수 있다")
    fun explainsObstacles() {
        val project: Project = projects.create(viewer)
        val url: String = urlOf(project)
        val without: Page = client.get(url)
        assertTrue("코드를 작성하는 에이전트(kotlin-backend)를 먼저 등록해야 합니다. 에이전트 추가" in without.text, without.text)
        assertEquals("/ui/agents/new", without.href("obstacle-link"))
        assertEquals(listOf("TRIAGE", "AUTO"), disabled(without))
        assertFalse("id=\"save\"" in without.html)
        // 화면을 연 사이에 에이전트를 지웠어도 서버가 다시 확인한다.
        val rejected: Page = post(url, "mode=TRIAGE")
        assertEquals(422, rejected.response.statusCode())
        assertTrue("role=\"alert\"" in rejected.html && "data-unsent=\"true\"" in rejected.html, rejected.html)
        assertEquals("TRIAGE" to null, mode(rejected) to sinceOf(project))

        registerAgent.execute(testCodex(name = "kotlin-backend"))
        val codex: Page = client.get(url)
        assertTrue("이 프로젝트의 작업 에이전트(kotlin-backend)는 Claude Code를 사용하지 않으므로" in codex.text, codex.text)
        assertEquals("/ui/projects/${project.id.value}/settings", codex.href("obstacle-link"))
        assertEquals(422, post(url, "mode=TRIAGE").response.statusCode())

        jdbcClient.sql("insert into project_issue_flow (project_id, mode, since, updated_at) values (?, 'TRIAGE', utc_timestamp(6), utc_timestamp(6))").param(project.id.value).update()
        assertEquals(url, choose(client.get(url), "OFF").location())
        assertEquals("OFF", mode(client.get(url)))
    }

    @Test
    @DisplayName("작은 이슈의 작업을 바로 시작하는 설정을 고를 수 있다. 보관한 프로젝트는 켤 수 없고, 모르는 값은 받지 않는다")
    fun rejectsUnavailableModes() {
        registerAgent.execute(testAgent())
        val project: Project = projects.create(viewer)
        val page: Page = client.get(urlOf(project))
        assertEquals(emptyList<String>(), disabled(page))
        choose(page, "AUTO")
        assertEquals("AUTO", mode(client.get(urlOf(project))))
        choose(client.get(urlOf(project)), "OFF")
        assertEquals(listOf(400, 400), listOf("mode=ALL", "").map { post(urlOf(project), it).response.statusCode() })

        val archived: Project = projects.create(viewer, ProjectState.ARCHIVED)
        val shown: Page = client.get(urlOf(archived))
        assertTrue("보관한 프로젝트라 켤 수 없습니다." in shown.text && "id=\"save\"" !in shown.html, shown.text)
        assertEquals(409, post(urlOf(archived), "mode=TRIAGE").response.statusCode())
        assertEquals("/ui/projects/${archived.id.value}/triage", post(urlOf(archived), "mode=OFF").location())
        assertEquals(null to null, sinceOf(project) to sinceOf(archived))
    }

    @Test
    @DisplayName("분류한 이슈를 최근에 등록한 것부터 상태, 종류, 등급, 결론, 이유, 추정 비용과 함께 보여 준다. 이슈의 제목과 이유는 글로만 보여 준다")
    fun listsTriages() {
        registerAgent.execute(testAgent())
        val project: Project = projects.create(viewer, name = "octo/shop")
        val other: Project = projects.create(viewer)
        val done = "kind = 'BUG', grade = 'T1', decision = 'WORK', reason = '[link](https://evil.example) <script>alert(1)</script> **고칩니다**', estimated_cost_usd = 0.0234, started_at = utc_timestamp(6), finished_at = utc_timestamp(6)"
        insertTriage(project, 7, "DONE", done)
        insertTriage(project, 9, "DONE", "kind = 'ENHANCEMENT', grade = 'T3', decision = 'NEEDS_DECISION', reason = '정할 것이 있습니다.', started_at = utc_timestamp(6) - interval 25 hour")
        insertTriage(project, 8, "DONE", "kind = 'QUESTION', grade = 'T2', decision = 'DUPLICATE', duplicate_of = 7, reason = '같은 내용입니다.', started_at = utc_timestamp(6) - interval 23 hour")
        insertTriage(project, 10, "FAILED", "failure_reason = '답의 형식이 맞지 않습니다: <i>', started_at = utc_timestamp(6)")
        insertTriage(project, 11, "WAITING", "failure_reason = '사용 한도에 도달했습니다.', next_attempt_at = utc_timestamp(6) + interval 150 second")
        insertTriage(project, 12, "RUNNING", "started_at = utc_timestamp(6)")
        insertTriage(project, 13, "WAITING", "")
        insertTriage(other, 99, "DONE", done)
        jdbcClient.sql("insert into issue_title (repo_key, issue_number, title, read_at) values (?, 7, '<b>로그인</b> 오류', utc_timestamp(6))").param(project.id.value).update()

        val page: Page = client.get(urlOf(project))

        assertEquals(listOf(13, 12, 11, 10, 9, 8, 7), Regex("id=\"issue-(\\d+)\"").findAll(page.html).map { it.groupValues[1].toInt() }.toList())
        assertEquals("https://github.com/octo/shop/issues/7", page.href("issue-7"))
        assertEquals("https://github.com/octo/shop/issues/7", page.href("issue-8-duplicate"))
        fun row(number: Int): String = page.text.substringAfter("\n#$number ").substringBefore("\n#")
        assertEquals("<b>로그인</b> 오류 [link](https://evil.example) <script>alert(1)</script> **고칩니다**\n분류 완료 버그 T1 작업 필요 추정 \$0.02 방금", row(7))
        assertEquals("같은 내용입니다.\n분류 완료 질문 T2 중복된 이슈 #7 23시간 전", row(8))
        assertTrue(row(9).endsWith("분류 완료 기능 개선 T3 사람의 결정 필요 1일 전"), row(9))
        assertEquals("답의 형식이 맞지 않습니다: <i>\n분류 실패 방금", row(10))
        assertEquals("2분 뒤에 다시 시도합니다. 직전에 실패한 이유: 사용 한도에 도달했습니다.\n대기 중 방금", row(11))
        assertEquals("분류 중 방금", row(12))
        assertFalse(listOf("<script>alert", "<b>", "<i>", "href=\"https://evil").any { it in page.html }, page.html)
        // 25시간 전에 시작한 것과 아직 시작하지 않은 것은 세지 않는다.
        assertTrue("최근 24시간 4/30개" in page.text && "id=\"waiting\"" !in page.html, page.text)

        (100..125).forEach { insertTriage(project, it, "DONE", done) }
        val full: String = client.get(urlOf(project)).text
        assertTrue("최근 24시간 30/30개" in full && "상한에 도달했습니다" !in full, full)
        choose(client.get(urlOf(project)), "TRIAGE")
        assertTrue("24시간 상한에 도달했습니다. 대기 중인 이슈는 여유가 생기면 이어서 분류합니다." in client.get(urlOf(project)).lines)
        (200..230).forEach { insertTriage(project, it, "WAITING", "") }
        assertEquals(50, Regex("id=\"issue-\\d+\"").findAll(client.get(urlOf(project)).html).count())
    }

    @Test
    @DisplayName("분류한 이슈마다 `ade` 라벨로 마지막에 맡긴 결과를 보여 준다. 시작했으면 작업의 링크, 시작하지 않았으면 그 이유다")
    fun showsAssignments() {
        registerAgent.execute(testAgent())
        val project: Project = projects.create(viewer, name = "octo/shop")
        val done = "kind = 'BUG', grade = 'T1', decision = 'WORK', reason = '고칩니다.', finished_at = utc_timestamp(6)"
        listOf(7, 8, 9).forEach { insertTriage(project, it, "DONE", done) }
        insertAssignment(project, 7, minutesAgo = 5, taskId = "tsk_old")
        insertAssignment(project, 7, minutesAgo = 1, taskId = "tsk_new")
        insertAssignment(project, 8, minutesAgo = 5, taskId = "tsk_other")
        insertAssignment(project, 8, minutesAgo = 1, refusal = "<b>octo</b>에게 쓰기 권한이 없습니다.")
        insertAssignment(projects.create(viewer), 9, minutesAgo = 1, taskId = "tsk_elsewhere")
        // 설정을 켜기 전에 등록해 분류하지 않은 이슈.
        insertAssignment(project, 3, minutesAgo = 2, taskId = "tsk_first")

        val page: Page = client.get(urlOf(project))

        assertEquals("/ui/tasks/tsk_new", page.href("issue-7-task"))
        assertTrue("작업을 시작하지 않았습니다. <b>octo</b>에게 쓰기 권한이 없습니다." in page.lines, page.text)
        assertEquals("/ui/tasks/tsk_first", page.href("issue-3-task"))
        assertTrue("분류 안 함" in page.text.substringAfter("\n#3 "), page.text)
        assertEquals(listOf("3-task", "7-task", "8-refusal", "8-task"), Regex("id=\"issue-(\\d+-(?:task|refusal))\"").findAll(page.html).map { it.groupValues[1] }.sorted().toList())
        assertFalse("<b>octo" in page.html, page.html)
        assertTrue("켠 뒤에 분류한 이슈부터 적용되므로, 이미 분류한 이슈에도 라벨을 직접 붙여 주세요." in page.text, page.text)
    }

    @Test
    @DisplayName("답을 기다리는 이슈에는 답변할 화면의 링크를 보여 준다. 그 화면에서 이 목록으로 돌아오고, 답하면 다시 분류한다")
    fun showsQuestions() {
        registerAgent.execute(testAgent())
        val project: Project = projects.create(viewer, name = "octo/shop")
        val held = "kind = 'BUG', grade = 'T2', decision = 'NEEDS_INFO', reason = '화면을 알 수 없습니다.', finished_at = utc_timestamp(6)"
        listOf(7, 8).forEach { insertTriage(project, it, "DONE", held) }
        jdbcClient.sql(
            "insert into inquiry (subject_kind, subject_id, repo, project_id, issue_number, question, options, recommended, status, asked_at, closed_at) " +
                "select 'TRIAGE', id, repo, project_id, issue_number, '부족한 내용을 알려 주세요.', '[\"로그인 화면입니다.\"]', 1, if(issue_number = 7, 'OPEN', 'WITHDRAWN'), utc_timestamp(6), if(issue_number = 7, null, utc_timestamp(6)) from issue_triage",
        ).update()

        val page: Page = client.get(urlOf(project))
        val link: String = checkNotNull(page.href("issue-7-question"))
        assertFalse("issue-8-question" in page.html, page.html)

        val question: Page = client.get(link)
        assertTrue("부족한 내용을 알려 주세요." in question.text && "로그인 화면입니다." in question.text, question.text)
        assertEquals(urlOf(project), question.href("triage"))
        assertFalse("id=\"task\"" in question.html || "id=\"goal\"" in question.html, question.html)

        val id: Long = jdbcClient.sql("select id from inquiry where issue_number = 7").query(Long::class.java).single()
        assertEquals(302, post("/ui/inquiries/$id/answer", "option=1").response.statusCode())
        val answered: Page = client.get(urlOf(project))
        assertFalse("issue-7-question" in answered.html, answered.html)
        assertTrue("대기 중" in answered.text.substringAfter("\n#7 ").substringBefore("\n#"), answered.text)
    }

    private fun insertAssignment(project: Project, number: Int, minutesAgo: Int, taskId: String? = null, refusal: String? = null) {
        jdbcClient.sql(
            "insert into issue_assignment (id, project_id, repo, issue_number, labeled_at, task_id, refusal, created_at) values (concat('asg_', replace(uuid(), '-', '')), ?, ?, ?, utc_timestamp(6) - interval $minutesAgo minute, ?, ?, utc_timestamp(6))",
        ).params(listOf(project.id.value, project.repository.name, number, taskId, refusal)).update()
    }

    private fun insertTriage(project: Project, number: Int, status: String, columns: String) {
        jdbcClient.sql(
            "insert into issue_triage set id = concat('tri_', replace(uuid(), '-', '')), project_id = ?, repo = ?, issue_number = ?, author = 'octocat', trusted = false, status = ?, created_at = utc_timestamp(6)${if (columns.isEmpty()) "" else ", $columns"}",
        ).params(project.id.value, project.repository.name, number, status).update()
    }

    private fun urlOf(project: Project): String = "/ui/projects/${project.id.value}/triage"

    private fun mode(page: Page): String? = Regex("<input type=\"radio\"[^>]* checked[^>]*>").find(page.html)?.value?.substringAfter("value=\"")?.substringBefore("\"")

    private fun disabled(page: Page): List<String> = Regex("<input type=\"radio\"[^>]* disabled[^>]*>").findAll(page.html).map { it.value.substringAfter("value=\"").substringBefore("\"") }.toList()

    private fun choose(page: Page, mode: String): Page = client.send(PageForm(page, "save").request(port, "mode" to mode))

    private fun post(path: String, body: String): Page = client.send(
        HttpRequest.newBuilder(URI("http://127.0.0.1:$port$path")).header("Content-Type", "application/x-www-form-urlencoded").POST(HttpRequest.BodyPublishers.ofString(body)),
    )

    private fun Page.location(): String = response.headers().firstValue("Location").orElseThrow { AssertionError("${response.statusCode()} $text") }.removePrefix("http://127.0.0.1:$port")

    private fun sinceOf(project: Project): LocalDateTime? =
        jdbcClient.sql("select since from project_issue_flow where project_id = ?").param(project.id.value).query { row, _ -> listOf(row.getObject("since", LocalDateTime::class.java)) }.optional().orElse(null)?.single()

    private fun databaseNow(): LocalDateTime = jdbcClient.sql("select utc_timestamp(6)").query(LocalDateTime::class.java).single()
}
