package com.ade.application

import com.ade.FakeAgentRunner
import com.ade.FakeUserGitHub
import com.ade.FakeWorkerConfiguration
import com.ade.FakeWorkspaceManager
import com.ade.MySqlTestConfiguration
import com.ade.TestLogin
import com.ade.TestProjects
import com.ade.api.ui.PageClient
import com.ade.domain.AgentOutcome
import com.ade.domain.AgentResult
import com.ade.domain.AttemptId
import com.ade.domain.CollectedChanges
import com.ade.domain.Project
import com.ade.domain.ProjectNotFoundException
import com.ade.domain.Task
import com.ade.domain.UnfinishedChange
import com.ade.domain.UnfinishedStatus
import com.ade.domain.UnfinishedUnavailableException
import com.ade.domain.UserRepository
import com.ade.domain.UserToken
import com.ade.domain.Viewer
import com.ade.testAgent
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.springframework.boot.test.web.server.LocalServerPort
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.jdbc.core.simple.JdbcClient

// 구현 시간이 초과된 작업의 변경분 보관과 인계. agent, 작업 공간, GitHub는 가짜다.
@Tag("db")
@Import(MySqlTestConfiguration::class, FakeWorkerConfiguration::class, TestProjects::class, TestLogin::class, FakeUserGitHub::class)
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = ["ade.mode=app", "ade.app.operator-id=7", "ade.worker.enabled=true", "ade.worker.initial-delay=1h"])
class UnfinishedChangeTest(
    @param:LocalServerPort private val port: Int,
    @param:Autowired private val login: TestLogin,
    @param:Autowired private val testProjects: TestProjects,
    @param:Autowired private val registerAgent: RegisterAgent,
    @param:Autowired private val submitProjectTask: com.ade.domain.TaskSubmitter,
    @param:Autowired private val projectCatalog: com.ade.domain.ProjectCatalog,
    @param:Autowired private val runNextTask: RunNextTask,
    @param:Autowired private val setKeepUnfinished: SetKeepUnfinished,
    @param:Autowired private val getUnfinished: GetUnfinished,
    @param:Autowired private val handOver: HandOverUnfinished,
    @param:Autowired private val deleteUnfinished: DeleteUnfinished,
    @param:Autowired private val expireUnfinished: ExpireUnfinished,
    @param:Autowired private val agentRunner: FakeAgentRunner,
    @param:Autowired private val workspaceManager: FakeWorkspaceManager,
    @param:Autowired private val userGitHub: FakeUserGitHub,
    @param:Autowired private val jdbcClient: JdbcClient,
) {
    private val viewer: Viewer = testProjects.viewer()
    private val token = UserToken("user-token")
    private val patch = "diff --git a/A.kt b/A.kt\n+fun unfinished() = Unit\n"

    @BeforeEach
    fun clean() {
        listOf("unfinished_change", "task_attempt_check", "task_attempt_usage", "task_attempt_quota", "task_attempt", "reply", "task").forEach { jdbcClient.sql("delete from $it").update() }
        jdbcClient.sql("update project set state = 'ARCHIVED'").update()
        agentRunner.reset()
        workspaceManager.reset()
        registerAgent.execute(testAgent(name = "kotlin-backend"))
        agentRunner.behavior = { AgentResult(AgentOutcome.TIMED_OUT, failureReason = "시간 초과") }
        workspaceManager.unfinished = CollectedChanges.Patch("a".repeat(40), patch)
    }

    @Test
    @DisplayName("켜지 않은 프로젝트는 보관하지 않고, 켠 프로젝트는 암호화해 24시간 보관한 뒤 관리자가 인계받는다")
    fun keepsOnlyWhenEnabled() {
        val project: Project = project()
        val off: Task = run(project, issue = 1)
        assertEquals(emptyList<UnfinishedChange>(), getUnfinished.execute(viewer, off.id))

        setKeepUnfinished.execute(viewer, token, project.id, true)
        val task: Task = run(project, issue = 2)

        val change: UnfinishedChange = getUnfinished.execute(viewer, task.id).single()
        assertEquals(UnfinishedStatus.STORED, change.status)
        assertEquals(java.time.Duration.ofHours(24), java.time.Duration.between(change.createdAt, change.expiresAt))
        val stored: ByteArray = jdbcClient.sql("select content from unfinished_change").query { row, _ -> row.getBytes(1) }.single()
        assertFalse("unfinished()" in String(stored, Charsets.ISO_8859_1))
        assertEquals(patch, String(handOver.execute(viewer, token, task.id, change.attemptId)))
        assertEquals("FAILED", jdbcClient.sql("select status from task where id = ?").param(task.id.value).query(String::class.java).single())
        assertEquals(1, count("select count(*) from project_audit where action = 'DOWNLOAD_UNFINISHED' and project_id = '${project.id.value}'"))
    }

    @Test
    @DisplayName("보관하지 못해도 원래의 실패 이유를 남기고, 사유를 구분해 적는다")
    fun recordsWhyNothingIsKept() {
        val project: Project = project()
        setKeepUnfinished.execute(viewer, token, project.id, true)

        workspaceManager.unfinished = CollectedChanges.None
        val unchanged: Task = run(project, issue = 1)
        workspaceManager.unfinished = CollectedChanges.Rejected("링크가 바뀌었습니다.")
        val rejected: Task = run(project, issue = 2)
        workspaceManager.unfinished = CollectedChanges.Patch("a".repeat(40), "+password = \"abcdef123456\"\n")
        val secret: Task = run(project, issue = 3)

        assertEquals(
            listOf(UnfinishedStatus.NO_CHANGES, UnfinishedStatus.REJECTED, UnfinishedStatus.REJECTED),
            listOf(unchanged, rejected, secret).map { getUnfinished.execute(viewer, it.id).single().status },
        )
        assertEquals(3, count("select count(*) from task where status = 'FAILED' and failure_reason = '시간 초과'"))
    }

    @Test
    @DisplayName("프로젝트의 보관 용량을 넘으면 앞의 것을 덮어쓰지 않고 새것을 보관하지 않는다")
    fun limitsProjectSize() {
        val project: Project = project()
        setKeepUnfinished.execute(viewer, token, project.id, true)
        val first: Task = run(project, issue = 1)
        jdbcClient.sql("update unfinished_change set size_bytes = ?").param(50 * 1024 * 1024).update()

        val second: Task = run(project, issue = 2)

        assertEquals(UnfinishedStatus.STORED, getUnfinished.execute(viewer, first.id).single().status)
        assertEquals(UnfinishedStatus.REJECTED, getUnfinished.execute(viewer, second.id).single().status)
    }

    @Test
    @DisplayName("관리자 권한을 잃었거나, 남의 프로젝트이거나, 손상됐거나, 만료됐거나, 삭제한 것은 인계받지 못한다")
    fun refusesHandOver() {
        val project: Project = project()
        setKeepUnfinished.execute(viewer, token, project.id, true)
        val task: Task = run(project, issue = 1)
        val attempt: AttemptId = getUnfinished.execute(viewer, task.id).single().attemptId
        fun refused() = assertThrows<UnfinishedUnavailableException> { handOver.execute(viewer, token, task.id, attempt) }

        grant(project, isAdmin = false)
        refused()
        assertThrows<UnfinishedUnavailableException> { setKeepUnfinished.execute(viewer, token, project.id, false) }
        grant(project, isAdmin = true)
        assertThrows<ProjectNotFoundException> { handOver.execute(testProjects.viewer(), token, task.id, attempt) }
        // 두 번 인계받아도 같다.
        repeat(2) { assertEquals(patch, String(handOver.execute(viewer, token, task.id, attempt))) }

        jdbcClient.sql("update unfinished_change set base_commit = ?").param("b".repeat(40)).update()
        refused()
        jdbcClient.sql("update unfinished_change set expires_at = created_at").update()
        refused()
        expireUnfinished.execute()
        assertEquals(UnfinishedStatus.EXPIRED, getUnfinished.execute(viewer, task.id).single().status)
        assertNull(jdbcClient.sql("select content from unfinished_change").query { row, _ -> row.getBytes(1) ?: ByteArray(0) }.single().takeIf { it.isNotEmpty() })

        val other: Task = run(project, issue = 2)
        val second: AttemptId = getUnfinished.execute(viewer, other.id).single().attemptId
        deleteUnfinished.execute(viewer, token, other.id, second)
        assertThrows<UnfinishedUnavailableException> { handOver.execute(viewer, token, other.id, second) }
        // 다른 작업의 주소로는 없는 것이다.
        assertThrows<ProjectNotFoundException> { handOver.execute(viewer, token, task.id, second) }
    }

    @Test
    @DisplayName("화면에서 보관을 켜고, 작업에서 들어가 patch를 내려받는다")
    fun handsOverOnScreen() {
        login.viewer = viewer
        val project: Project = project()
        val client = PageClient(port)
        assertTrue("지금은 보관하지 않습니다." in client.get("/ui/projects/${project.id.value}/unfinished").text)
        assertEquals(302, post("/ui/projects/${project.id.value}/unfinished", "kept=true").statusCode())
        assertTrue("지금은 보관합니다." in client.get("/ui/projects/${project.id.value}/unfinished").text)

        val task: Task = run(project, issue = 1)
        val path = "/ui/tasks/${task.id.value}/unfinished"
        assertEquals(path, client.get("/ui/tasks/${task.id.value}").href("unfinished"))
        assertTrue("보관 중" in client.get(path).text)
        val downloaded: HttpResponse<String> = post("$path/${getUnfinished.execute(viewer, task.id).single().attemptId.value}/download", "")

        assertEquals(200, downloaded.statusCode())
        assertEquals(patch, downloaded.body())
        assertTrue(downloaded.headers().firstValue("Content-Disposition").get().startsWith("attachment"))
    }

    private fun post(path: String, form: String): HttpResponse<String> = HttpClient.newHttpClient().send(
        HttpRequest.newBuilder(URI("http://127.0.0.1:$port$path")).header("Content-Type", "application/x-www-form-urlencoded").POST(HttpRequest.BodyPublishers.ofString(form)).build(),
        HttpResponse.BodyHandlers.ofString(),
    )

    private fun project(): Project = testProjects.create(viewer).also { grant(it, isAdmin = true) }

    private fun grant(project: Project, isAdmin: Boolean) {
        userGitHub.repositories[project.repository.installationId] = listOf(UserRepository(project.repository, isAdmin))
    }

    private fun run(project: Project, issue: Int): Task {
        val order = com.ade.domain.TaskOrder(projectCatalog.getReady(project.ref), issue, null, null, "kotlin-backend", emptyList())
        val task: Task = submitProjectTask.submit(order).task
        runNextTask.execute()
        return task
    }

    private fun count(sql: String): Int = jdbcClient.sql(sql).query(Int::class.java).single()
}
