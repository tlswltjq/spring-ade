package com.ade.api.ui

import com.ade.FakeProjectScreens
import com.ade.MySqlTestConfiguration
import com.ade.TestLogin
import com.ade.TestProjects
import com.ade.WithoutSubscription
import com.ade.application.RegisterAgent
import com.ade.domain.AgentResources
import com.ade.domain.AgentRuntime
import com.ade.domain.AgentWork
import com.ade.domain.AutoMergeState
import com.ade.domain.Check
import com.ade.domain.GitHubInstallation
import com.ade.domain.GitHubRepository
import com.ade.domain.GitHubUnavailableException
import com.ade.domain.InstallationStatus
import com.ade.domain.IssueRefusedException
import com.ade.domain.Project
import com.ade.domain.ProjectChangedException
import com.ade.domain.ProjectId
import com.ade.domain.ProjectMover
import com.ade.domain.ProjectRegistration
import com.ade.domain.ProjectRevision
import com.ade.domain.ProjectSettings
import com.ade.domain.ProjectState
import com.ade.domain.ProjectVerification
import com.ade.domain.QueueEntry
import com.ade.domain.RecheckId
import com.ade.domain.RepositoryCandidate
import com.ade.domain.RepositoryNotRegistrableException
import com.ade.domain.RevisionNotVerifiedException
import com.ade.domain.SettingsRejectedException
import com.ade.domain.SettingsSuggestion
import com.ade.domain.UserId
import com.ade.domain.VerificationId
import com.ade.domain.VerificationStatus
import com.ade.domain.Viewer
import com.ade.domain.WorkObstacle
import com.ade.domain.WorkReadinessReader
import com.ade.storage.ProjectAuditRepository
import com.ade.storage.ProjectWorkRepository
import com.ade.testAgent
import com.ade.testAnalyst
import com.ade.testCodex
import com.ade.testIssue
import com.ade.without
import java.math.BigDecimal
import java.net.URI
import java.net.http.HttpRequest
import java.time.Duration
import java.time.Instant
import java.util.TimeZone
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.context.annotation.Import
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.jdbc.datasource.DriverManagerDataSource
import org.testcontainers.mysql.MySQLContainer

// 프로젝트의 화면. 등록과 확인, GitHub는 대신하는 것(FakeProjectScreens)을 부른다. form은 화면에 있는 칸만 모아 보낸다.
@Tag("db")
@Import(MySqlTestConfiguration::class, TestLogin::class, TestProjects::class, FakeProjectScreens::class)
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = ["ade.mode=app", "ade.github.git-url=https://github.com"])
class ProjectPageTest(
    @param:LocalServerPort private val port: Int,
    @param:Autowired private val login: TestLogin,
    @param:Autowired private val projects: TestProjects,
    @param:Autowired private val fake: FakeProjectScreens,
    @param:Autowired private val registerAgent: RegisterAgent,
    @param:Autowired private val projectMover: ProjectMover,
    @param:Autowired private val auditRepository: ProjectAuditRepository,
    @param:Autowired private val jdbcClient: JdbcClient,
    @param:Autowired private val mysql: MySQLContainer,
) {
    private val client = PageClient(port)
    private lateinit var viewer: Viewer

    // 같은 DB를 쓰는 다른 테스트를 위해 끝난 뒤에도 지운다.
    @AfterEach
    fun clean() {
        listOf("issue_triage", "project_issue_flow", "submission_key", "analysis_question", "analysis_proposal", "analysis", "pull_request", "auto_merge", "task_fix", "task_prior", "task", "issue_title", "filed_issue", "agent_version", "agent").forEach { jdbcClient.sql("delete from $it").update() }
    }

    @BeforeEach
    fun reset() {
        fake.reset()
        clean()
        viewer = projects.viewer()
        login.viewer = viewer
    }

    @Test
    @DisplayName("대기열은 분류와 분석, 구현, 현재 리뷰를 작업 공간 안에서 한 번씩 센다")
    fun showsWorkQueue() {
        registerAgent.execute(testAnalyst())
        val shop = projects.create(viewer, name = "octo/shop")
        val blog = projects.create(viewer, name = "octo/blog")
        val path = "/ui/projects/queue"
        assertTrue(path in client.get("/ui/projects").html)
        assertTrue("대기 중이거나 실행 중인 일이 없습니다" in client.get(path).text)
        projects.insertTask(projects.create(projects.viewer()), "RUNNING", 9)
        projects.insertTask(projects.create(viewer, ProjectState.ARCHIVED), "QUEUED", 10)
        projects.insertTask(shop, "FAILED", 6)
        projects.insertTask(shop, "QUEUED", 1)
        val task = projects.insertTask(blog, "RUNNING", 2)
        pullRequest(task, 20, "OPEN")
        jdbcClient.sql("update task set fix_number = 1 where id = ?").param(task).update()
        jdbcClient.sql("insert into task_fix (task_id, fix_number, kind, head_commit, reviewer, created_at) values (?, 1, 'MERGE_REVIEW', 'c1', 'reviewer', now(6))").param(task).update()
        jdbcClient.sql("insert into analysis (id, repo, project_id, issue_number, agent_name, status, created_at) values ('ana_queue', 'octo/shop', ?, 3, 'analyst', 'RUNNING', now(6))").param(shop.id.value).update()
        flow(blog, "TRIAGE", since = "utc_timestamp(6) - interval 1 hour")
        jdbcClient.sql("insert into issue_triage (id, project_id, repo, issue_number, author, trusted, status, created_at, next_attempt_at) values ('tri_queue', ?, 'octo/blog', 4, 'owner', true, 'WAITING', now(6), now(6) + interval 1 day)").param(blog.id.value).update()

        val page = client.get(path)
        listOf("실행 중 2건", "대기 중 2건", "분류 · 이슈 #4", "재시도 가능", "분석 · 이슈 #3", "구현 · 이슈 #1", "병합 전 리뷰 · PR #20").forEach {
            assertTrue(it in page.text, page.text)
        }
        assertTrue("/ui/tasks/$task" in page.html)
        assertTrue("/ui/projects/${blog.id.value}/issues/4" in page.html)
        assertTrue("/ui/analyses/ana_queue" in page.html)
    }

    @Test
    @DisplayName("대기열을 나눠 봐도 전체 수가 같고 없는 쪽은 첫 쪽으로 돌아간다")
    fun pagesWorkQueue() {
        val shop = projects.create(viewer)
        repeat(31) { projects.insertTask(shop, "QUEUED", it + 1) }
        val path = "/ui/projects/queue"
        assertTrue("page=2" in client.get(path).html)
        val second = client.get("$path?page=2")
        assertTrue("대기 중 31건" in second.text, second.text)
        assertEquals(1, Regex("구현 · 이슈").findAll(second.text).count())
        assertTrue("page=2" in client.get("$path?page=3").html)
    }

    @Test
    @DisplayName("이슈 자동 처리를 꺼서 실행되지 않을 분류는 대기열에 넣지 않는다. 이미 실행 중인 분류는 보여 준다")
    fun hidesTriageThatWillNotRun() {
        val off = projects.create(viewer, name = "octo/off")
        val never = projects.create(viewer, name = "octo/never")
        val on = projects.create(viewer, name = "octo/on")
        // 껐을 때 실행 중이던 분류가 실패해 다시 대기 상태가 됐다. 다시 켤 때까지 아무도 꺼내지 않는다.
        flow(off, "OFF", since = null)
        triage("tri_off", off, 11, "WAITING")
        triage("tri_running", off, 12, "RUNNING")
        // 설정을 저장한 적이 없는 프로젝트다.
        triage("tri_never", never, 13, "WAITING")
        // 켜기 전에 접수한 것은 분류하지 않는다.
        flow(on, "TRIAGE", since = "utc_timestamp(6) - interval 1 hour")
        triage("tri_before", on, 14, "WAITING", createdAt = "utc_timestamp(6) - interval 2 hour")
        triage("tri_due", on, 15, "WAITING")

        val page = client.get("/ui/projects/queue")
        assertTrue("실행 중 1건" in page.text && "대기 중 1건" in page.text, page.text)
        assertTrue("분류 · 이슈 #12" in page.text && "분류 · 이슈 #15" in page.text, page.text)
        listOf(11, 13, 14).forEach { assertFalse("분류 · 이슈 #$it" in page.text, page.text) }
    }

    @Test
    @DisplayName("대기열의 접수 시각과 재시도 시각은 서버의 시간대나 DB 연결 설정과 관계없이 저장한 UTC 그대로 읽는다")
    fun readsQueueTimesAsStored() {
        val blog = projects.create(viewer)
        flow(blog, "TRIAGE", since = "'2027-01-01 00:00:00'")
        jdbcClient.sql("insert into issue_triage (id, project_id, repo, issue_number, author, trusted, status, created_at, next_attempt_at) values ('tri_zone', ?, 'octo/blog', 4, 'owner', true, 'WAITING', '2027-01-02 01:00:00', '2027-01-02 02:30:00')")
            .param(blog.id.value).update()
        val zone: TimeZone = TimeZone.getDefault()
        TimeZone.setDefault(TimeZone.getTimeZone("Asia/Seoul"))
        try {
            // MySQL driver는 연결을 만들 때 JVM의 시간대를 기억한다. 한국 시간대의 서버처럼 새 연결로 읽는다.
            // application.yml의 connectionTimeZone을 주지 않은 연결이다. driver가 datetime을 JVM의 시간대로 풀이해도 읽은 값이 같아야 한다.
            val connection = JdbcClient.create(DriverManagerDataSource(mysql.jdbcUrl, mysql.username, mysql.password))
            val entry: QueueEntry = ProjectWorkRepository(connection).readQueue(listOf(blog.id), 0).entries.single()
            assertEquals(Instant.parse("2027-01-02T01:00:00Z"), entry.created)
            assertEquals(Instant.parse("2027-01-02T02:30:00Z"), entry.retry)
        } finally {
            TimeZone.setDefault(zone)
        }
    }

    @Test
    @DisplayName("프로젝트마다 상태와 맡긴 일의 수를 보여 준다. 다른 사람의 것은 보이지 않고, 보관한 것은 따로 둔다")
    fun listsProjects() {
        assertTrue("저장소 가져오기" in client.get("/ui/projects").text)
        // 맡을 에이전트가 없으면 기다리는 작업이 내 차례다.
        registerAgent.execute(testAgent())
        val ready: Project = projects.create(viewer)
        projects.insertTask(ready, "QUEUED")
        projects.insertTask(ready, "FAILED", issue = 2)
        projects.insertTask(ready, "RUNNING", issue = 3)
        val blocked: Project = projects.create(viewer, ProjectState.BLOCKED)
        jdbcClient.sql("update project set blocked_reason = 'App의 설치가 <b>지워졌습니다</b>.' where id = ?").param(blocked.id.value).update()
        val archived: Project = projects.create(viewer, ProjectState.ARCHIVED)
        val foreign: Project = projects.create(projects.viewer())

        val page: Page = client.get("/ui/projects")
        assertEquals(200, page.response.statusCode())
        assertTrue("프로젝트" to true in page.menu, page.menu.toString())
        assertEquals("/ui/inbox", page.href("${ready.id.value}-todo"))
        assertTrue("할 일 1건 · 실패 1" in page.lines && "ADE 진행 중 1건" in page.lines && "대기 중 1건" in page.lines, page.text)
        assertTrue("마지막 활동 방금 PR을 리뷰하지 않음" in page.lines, page.text)
        // 할 일이 없으면 link도 없다. 보관한 것은 접어 둔다.
        assertFalse("${archived.id.value}-todo" in page.html)
        assertTrue("보관됨 1" in page.lines && "<details id=\"archived\"" in page.html, page.text)
        assertTrue(page.text.contains("App의 설치가 <b>지워졌습니다</b>."), page.text)
        assertFalse("<b>" in page.html)
        assertTrue(page.text.indexOf(archived.repository.name) > page.text.indexOf(blocked.repository.name))
        assertFalse(foreign.id.value in page.html || foreign.repository.name in page.html)
    }

    @Test
    @DisplayName("왼쪽 메뉴에서 자기의 프로젝트로 바로 가고, 지금 보는 곳을 표시한다. 보관한 것과 다른 사람의 것은 없다")
    fun listsProjectsInMenu() {
        val shop: Project = projects.create(viewer, name = "octo/shop")
        val old: Project = projects.create(viewer, ProjectState.ARCHIVED, "octo/old")
        projects.create(viewer, ProjectState.PAUSED, "octo/<b>blog</b>")
        projects.create(projects.viewer(), name = "secret/vault")
        // 테스트의 프로젝트는 등록한 때가 모두 같아 차례가 정해져 있지 않다.
        fun menu(selected: String): Set<Pair<String, Boolean>> = setOf("프로젝트", "할 일", "작업", "분석", "에이전트", "shop", "<b>blog</b>").map { it to (it == selected) }.toSet()
        fun shown(path: String): Set<Pair<String, Boolean>> = client.get(path).menu.also { assertEquals(7, it.size, path) }.toSet()

        val home: Page = client.get("/ui/projects")
        assertEquals(menu("프로젝트"), shown("/ui/projects"))
        assertEquals(listOf("프로젝트", "할 일", "작업", "분석", "에이전트"), home.menu.take(5).map { it.first })
        assertFalse("vault" in home.html || "<b>" in home.html)
        assertTrue("href=\"/ui/projects/${shop.id.value}\"" in home.html.substringBefore("</header>"))
        // 프로젝트의 화면이면 어느 tab이든 그 프로젝트를 고른 것이다.
        listOf("", "/issues", "/settings").forEach { assertEquals(menu("shop"), shown("/ui/projects/${shop.id.value}$it"), it) }
        // 메뉴에 없는 프로젝트의 화면이면 "프로젝트"를 고른 것이다.
        listOf("/ui/projects/import", "/ui/projects/${old.id.value}", "/ui/migration").forEach { assertEquals(menu("프로젝트"), shown(it), it) }
        assertEquals(menu("에이전트"), shown("/ui/agents/new"))
    }

    @Test
    @DisplayName("에이전트의 화면에는 내 작업 공간의 프로젝트만 쓰는 곳으로 보인다. 남의 것은 이름도, 기다리는 작업의 수도 없다")
    fun showsOwnProjectsOnAgents() {
        registerAgent.execute(testAgent(name = "kotlin-backend"))
        val shop: Project = projects.create(viewer, name = "octo/shop")
        projects.insertTask(shop, "QUEUED")
        val pages: List<String> = listOf("/ui/agents", "/ui/agents/kotlin-backend", "/ui/agents/kotlin-backend/edit")
        pages.forEach { assertTrue("octo/shop" in client.get(it).text, it) }
        assertEquals("/ui/projects/${shop.id.value}", Regex("href=\"([^\"]*)\"[^>]*>octo/shop<").find(client.get(pages[1]).html)?.groupValues?.get(1))
        assertTrue(client.get(pages[1]).text.contains("작업 1개가"))

        login.viewer = projects.viewer()

        pages.forEach { path ->
            val page: Page = client.get(path)
            assertEquals(200, page.response.statusCode())
            assertFalse("octo/shop" in page.html || shop.id.value in page.html || "작업 1개" in page.html, page.text)
        }
        assertTrue("내 프로젝트 가운데 이 에이전트를 쓰는 곳이 없습니다." in client.get(pages[1]).lines)
    }

    @Test
    @DisplayName("작업의 화면에는 프로젝트의 이름과 링크가 줄마다 있고, 저장소의 목록은 메뉴와 겹쳐 뺀다. 프로젝트가 아닌 저장소는 이름만 보인다")
    fun marksProjectsOnTasks() {
        registerAgent.execute(testAgent())
        val shop: Project = projects.create(viewer, name = "octo/shop")
        val task: String = projects.insertTask(shop, "QUEUED", issue = 7)
        jdbcClient.sql(
            "insert into task (id, repo, issue_number, base_branch, status, created_at, updated_at) values ('tsk_old', 'octo/old', 1, 'main', 'FAILED', now(6), now(6))",
        ).update()

        val page: Page = client.get("/ui/tasks")

        assertEquals("/ui/projects/${shop.id.value}", page.href("$task-project"))
        assertTrue(page.lines.any { it.startsWith("#7 순서가 되면 시작합니다 shop 대기 중") } && page.lines.any { it.startsWith("#1 octo/old 실패") }, page.text)
        assertFalse("id=\"repo-" in page.html)
        // 옮기지 않은 옛 저장소도 골라 볼 수 있다.
        val old: Page = client.get("/ui/tasks?repo=octo/old")
        assertEquals("octo/old", PageForm(old, "filter").fields["repo"])
        assertEquals("FAILED", PageForm(client.get("/ui/tasks?stage=FAILED"), "filter").fields["stage"])
        assertTrue(old.lines.any { it.startsWith("#1 실패") } && old.lines.none { it.startsWith("#7 ") }, old.text)
    }

    @Test
    @DisplayName("첫 화면에 모든 프로젝트의 할 일과 진행 중인 작업을 나눠 이슈의 제목과 함께 보여 준다. 끝난 것, 보관한 프로젝트의 것, 다른 사람의 것은 뺀다")
    fun showsOngoingTasks() {
        val shop: Project = projects.create(viewer, name = "octo/shop")
        val blog: Project = projects.create(viewer, name = "octo/blog")
        registerAgent.execute(testAgent())
        assertTrue("끝나지 않은 작업이 없습니다." in client.get("/ui/projects").text)
        projects.insertTask(shop, "QUEUED", issue = 1)
        val running: String = projects.insertTask(blog, "RUNNING", issue = 2)
        pullRequest(projects.insertTask(shop, "PR_OPENED", issue = 3), 30, "OPEN")
        pullRequest(projects.insertTask(shop, "PR_OPENED", issue = 4), 40, "MERGED")
        jdbcClient.sql("update task set failure_reason = '<b>검증</b> 실패' where id = ?").param(projects.insertTask(blog, "FAILED", issue = 1)).update()
        projects.insertTask(projects.create(viewer, ProjectState.ARCHIVED, "octo/old"), "FAILED", issue = 5)
        projects.insertTask(projects.create(projects.viewer(), name = "secret/vault"), "RUNNING", issue = 6)
        // 이슈의 화면을 열면 제목을 적어 둔다. 번호가 같아도 프로젝트마다 따로다.
        fake.issues.issues["octo/shop"] = listOf(testIssue(1, "장바구니 비우기"), testIssue(3, "<b>결제</b> 고치기"))
        fake.issues.issues["octo/blog"] = listOf(testIssue(2, "글 목록"))
        listOf(shop, blog).forEach { client.get("/ui/projects/${it.id.value}/issues") }

        val page: Page = client.get("/ui/projects")

        // 사람의 차례인 것은 위에, 나머지는 아래에 한 번씩만 보인다.
        assertEquals(listOf("내 할 일 2건", "ADE 진행 중 1건", "대기 중 1건"), page.lines.dropWhile { it != "내 할 일 2건" }.take(3), page.text)
        assertEquals(
            setOf("PR을 검토하고 병합해 주세요 shop #3 <b>결제</b> 고치기 PR을 연 지 1분 미만", "실패한 작업을 다시 시도하거나 그만두세요 blog #1 실패한 지 1분 미만"),
            page.lines.subList(page.lines.indexOf("내 할 일") + 1, page.lines.indexOf("진행 중인 작업")).toSet(),
        )
        val start: Int = page.lines.indexOf("작업 프로젝트 상태 PR 업데이트")
        assertEquals(listOf("#2 글 목록 blog 실행 중 ADE 차례 작업 업데이트 방금", "#1 장바구니 비우기 순서가 되면 시작합니다 shop 대기 중 ADE 차례 작업 업데이트 방금"), page.lines.subList(start + 1, start + 3))
        assertFalse("<b>" in page.html)
        assertEquals("/ui/inbox", page.href("todo-count"))
        // 하나도 없는 상태는 나오지 않는다.
        assertEquals(listOf("전체 작업 모든 상태", "대기 중 1", "실행 중 1", "검토 중 1", "실패 1", "종료 1", "내 프로젝트"), page.lines.dropWhile { it != "전체 작업 모든 상태" }.take(7))
        assertEquals("/ui/tasks?stage=RUNNING", page.href("ongoing-running"))
        assertEquals("/ui/projects/${blog.id.value}", page.href("$running-project"))
        assertTrue("#2 글 목록" in client.get(page.href(running)).text)

        // GitHub에서 제목이 바뀌면 이슈의 화면을 열 때 따라간다. 이름이 같은 저장소가 있으면 주인도 적는다.
        fake.issues.issues["octo/blog"] = listOf(testIssue(2, "글 목록 나누기"))
        client.get("/ui/projects/${blog.id.value}/issues/2")
        projects.create(viewer, name = "team/blog")
        assertTrue("#2 글 목록 나누기 octo/blog 실행 중 ADE 차례 작업 업데이트 방금" in client.get("/ui/projects").lines)
    }

    @Test
    @DisplayName("할 일은 오래 기다린 다섯 개까지 보여 주고 나머지는 할 일의 화면으로 잇는다. 기다리는 작업이 많아도 도는 작업이 밀려나지 않는다")
    fun limitsOngoingTasks() {
        registerAgent.execute(testAgent())
        val project: Project = projects.create(viewer)
        repeat(5) { projects.insertTask(project, "FAILED", issue = it + 1) }
        projects.insertTask(project, "RUNNING", issue = 20)
        assertFalse("more-todos" in client.get("/ui/projects").html)
        val oldest: String = projects.insertTask(project, "FAILED", issue = 6)
        jdbcClient.sql("update task set updated_at = utc_timestamp(6) - interval 5 hour where id = ?").param(oldest).update()
        repeat(12) { projects.insertTask(project, "QUEUED", issue = it + 30) }

        val page: Page = client.get("/ui/projects")

        assertEquals("/ui/inbox", page.href("more-todos"))
        val todos: List<String> = page.lines.filter { it.startsWith("실패한 작업을 ") }
        assertTrue(todos.size == 5 && " #6 실패한 지 5시간" in todos.first(), page.text)
        assertTrue("할 일 6건 모두 보기" in page.text && "대기 중 12건" in page.lines, page.text)
        assertEquals(listOf(1, 10), listOf(" 실행 중 ", " 대기 중 ").map { badge -> page.lines.count { badge in it && it.endsWith("방금") } })
    }

    @Test
    @DisplayName("할 일도 작업도 없으면 프로젝트의 상태로 다음에 할 것을 말한다. 맡길 수 있는 프로젝트가 있으면 그것이 먼저다")
    fun guidesWhenIdle() {
        projects.create(viewer, ProjectState.ARCHIVED)
        val archived: Page = client.get("/ui/projects")
        assertTrue("모든 프로젝트를 보관했습니다" in archived.lines && "저장소 가져오기" in archived.text, archived.text)

        val paused: Project = projects.create(viewer, ProjectState.PAUSED)
        click(client.get("/ui/projects"), "start-button")
        assertEquals("ResumeProject ${paused.version}", fake.calls.last())
        val verifying: Project = projects.create(viewer, ProjectState.VERIFYING)
        assertEquals("/ui/projects/${verifying.id.value}/settings#verification", client.get("/ui/projects").href("start"))
        val draft: Project = projects.create(viewer, ProjectState.DRAFT)
        val setup: Page = client.get("/ui/projects")
        assertEquals("/ui/projects/${draft.id.value}/settings", setup.href("start"))
        assertFalse("맡깁니다" in setup.text, setup.text)

        // 에이전트가 없으면 맡길 수 없다.
        val ready: Project = projects.create(viewer)
        assertEquals("/ui/agents/new", client.get("/ui/projects").href("start"))
        registerAgent.execute(testAgent())
        assertEquals("/ui/projects/${ready.id.value}/issues", client.get("/ui/projects").href("start"))

        // 접근을 잃은 것은 할 일이다.
        val blocked: Project = projects.create(viewer, ProjectState.BLOCKED)
        val lost: Page = client.get("/ui/projects")
        assertEquals("/ui/projects/${blocked.id.value}", lost.href("${blocked.id.value}-blocked"))
        assertTrue("내 할 일 1건" in lost.lines && "id=\"start\"" !in lost.html, lost.text)
    }

    @Test
    @DisplayName("설정 파일로 쓰던 때의 기록이 있으면 알려 주고, 미리 본 뒤 고른 프로젝트로 옮긴다. 옮길 수 없으면 이유만 보여 준다")
    fun migratesOldRecords() {
        assertFalse("/ui/migration" in client.get("/ui/projects").html)
        val project: Project = projects.create(viewer)
        fun insertOld(status: String) = jdbcClient.sql(
            "insert into task (id, repo, issue_number, base_branch, status, created_at, updated_at) values ('tsk_old', 'octo/old', 1, 'main', ?, now(6), now(6))",
        ).param(status).update()
        fun preview(): Page = client.get("/ui/migration?name=octo/old&project=${project.id.value}")
        insertOld("RUNNING")
        assertEquals("/ui/migration", client.get("/ui/projects").href("migration"))
        assertTrue("실행 중인 작업이나 분석이 있습니다." in preview().text)
        assertFalse("id=\"apply\"" in preview().html)

        jdbcClient.sql("update task set status = 'QUEUED'").update()
        assertTrue("작업 1개, 분석 0개" in client.get("/ui/migration").text)
        val page: Page = preview()
        assertTrue("저장소의 이름이 다릅니다." in page.text)
        assertEquals("/ui/migration", click(page, "apply").location())
        assertEquals(project.id.value, jdbcClient.sql("select project_id from task").query(String::class.java).single())
        assertTrue("옮길 기록이 없습니다." in client.get("/ui/migration").text)
    }

    @Test
    @DisplayName("상태마다 다음에 할 일과, 막혔으면 그 이유와 다시 연결하는 방법을 보여 준다")
    fun showsNextStep() {
        fun step(state: ProjectState, prepare: (Project) -> Unit = {}): String {
            val project: Project = projects.create(viewer, state)
            prepare(project)
            return client.get("/ui/projects/${project.id.value}").also { assertEquals(200, it.response.statusCode()) }.lines.let { lines -> lines[lines.indexOf("다음 단계") + 1] }
        }
        assertEquals("작업을 맡을 수 있는 에이전트가 없습니다.", step(ProjectState.READY).substringBefore(" 에이전트 추가"))
        registerAgent.execute(testAgent())
        // 분석을 할 수 없으면 작업만 말하고, 그 이유와 갈 곳을 함께 적는다. 따로 한 줄을 두지 않는다.
        assertEquals("이슈를 골라 작업을 맡깁니다. 분석을 맡을 수 있는 에이전트가 없습니다. 에이전트 추가", step(ProjectState.READY))
        registerAgent.execute(testAnalyst())
        assertEquals("이슈를 골라 작업이나 분석을 맡깁니다.", step(ProjectState.READY))
        assertEquals("답을 기다리는 작업이 1개 있습니다. 답하면 멈춘 일을 이어서 합니다.", step(ProjectState.READY) { projects.insertTask(it, "ASKED") })
        assertEquals("검토할 PR이 1개 있습니다.", step(ProjectState.READY) { pullRequest(projects.insertTask(it, "PR_OPENED"), 1, "OPEN") })
        assertTrue(step(ProjectState.DRAFT).startsWith("아직 시작하지 않았습니다."))
        assertTrue(step(ProjectState.VERIFYING).startsWith("검증이 도는지 확인하고 있습니다."))
        listOf(
            VerificationStatus.SUCCEEDED to "설정을 확인했습니다.", VerificationStatus.FAILED to "저장한 설정으로 검증이 통과하지 못했습니다.", VerificationStatus.INTERRUPTED to "설정을 저장했습니다. 검증이 통과하면 시작합니다.",
        ).forEach { (status, expected) ->
            assertTrue(step(ProjectState.DRAFT) { fake.verification = verification(projects.addRevision(it), status) }.startsWith(expected), expected)
        }

        val paused: Project = projects.create(viewer, ProjectState.PAUSED)
        val page: Page = client.get("/ui/projects/${paused.id.value}")
        assertEquals("/ui/projects/${paused.id.value}", click(page, "step-1-button").location())
        assertEquals("ResumeProject ${paused.version}", fake.calls.last())

        val blocked: Project = projects.create(viewer, ProjectState.BLOCKED)
        jdbcClient.sql("update project set blocked_reason = 'App의 설치가 지워졌습니다.' where id = ?").param(blocked.id.value).update()
        val lost: Page = client.get("/ui/projects/${blocked.id.value}")
        assertTrue("App의 설치가 지워졌습니다." in lost.text, lost.text)
        assertEquals("/ui/installations/new", lost.href("step-1"))
        click(lost, "step-1-button")
        assertEquals("RecheckProject", fake.calls.last())

        click(client.get("/ui/projects/${projects.create(viewer, ProjectState.ARCHIVED).id.value}"), "step-1-button")
        assertEquals("RestoreProject", fake.calls.last())
    }

    @Test
    @DisplayName("다시 확인하기 전에 함께 확인할 프로젝트를, 한 뒤에는 풀리고 막힌 프로젝트를 보여 준다. 새로 고쳐도 남고, 닫으면 사라진다")
    fun rechecksAccess() {
        val project: Project = projects.create(viewer, ProjectState.PAUSED, "octo/shop")
        projectMover.block(project.id, "권한이 없습니다.")
        val url = "/ui/projects/${project.id.value}"
        val alone: String = client.get(url).text
        assertTrue("다시 확인하면 ${viewer.login} 계정에 설치한 GitHub App의 권한을 봅니다." in alone, alone)
        val lost: Project = projects.create(viewer, name = "octo/<b>blog</b>")
        listOf("octo/c", "octo/d", "octo/e").forEach { projects.create(viewer, name = it) }
        val foreign: Project = projects.create(projects.viewer(), name = "secret/vault")

        val before: Page = client.get(url)
        assertTrue("같은 설치의 octo/<b>blog</b>, octo/c, octo/d 외 1개 프로젝트도 볼 수 없게 됐으면 바로 멈추고" in before.text, before.text)
        fake.onRecheck = {
            val last: Long = auditRepository.findLastId()
            projectMover.block(lost.id, "<i>App</i>이 저장소를 볼 수 없습니다.")
            projectMover.block(foreign.id, "남의 이유")
            projectMover.unblock(project.id, viewer.userId)
            RecheckId(viewer.gitHubUserId, last, auditRepository.findLastId())
        }
        val location: String = click(before, "step-1-button").location()

        repeat(2) {
            val after: Page = client.get(location)
            assertTrue("접근 복구 octo/shop 권한을 되찾았습니다. 다시 시작해야 일을 맡습니다." in after.lines, after.text)
            assertTrue("접근 불가 octo/<b>blog</b> <i>App</i>이 저장소를 볼 수 없습니다. 실행 중이던 일이 있으면 취소했습니다." in after.lines, after.text)
            assertEquals("/ui/projects/${lost.id.value}", after.href("recheck-${lost.id.value}"))
            assertFalse("<b>" in after.html || "<i>" in after.html || "vault" in after.html || "남의 이유" in after.html)
            assertEquals(url, after.href("close-recheck"))
        }
        assertFalse("권한을 다시 확인했습니다." in client.get(url).text)

        // 주소를 고쳐도 자기의 프로젝트만 나오고, 모양이 다르면 보이지 않는다.
        val forged: Page = client.get("$url?rechecked=${foreign.repository.installationId}-0-999999999999999999")
        assertTrue("권한을 다시 확인했습니다." in forged.text && "vault" !in forged.html && "blog" !in forged.text, forged.text)
        listOf("", "x", "1-2", "1-2-3-4", "9999999999999999999-1-2", "-1-2-3", "%3Cb%3E").forEach {
            val page: Page = client.get("$url?rechecked=$it")
            assertEquals("200 false", "${page.response.statusCode()} ${"권한을 다시 확인했습니다." in page.text}", it)
        }
        assertEquals(404, client.get("/ui/projects/${foreign.id.value}?rechecked=1-0-9").response.statusCode())
    }

    @Test
    @DisplayName("다시 확인해도 볼 수 없으면 막힌 채라고 하고, GitHub에 닿지 않으면 확인했다고 하지 않는다")
    fun staysBlocked() {
        val project: Project = projects.create(viewer, ProjectState.BLOCKED)
        val page: Page = client.get("/ui/projects/${project.id.value}")
        val still: Page = client.get(click(page, "step-1-button").location())
        assertTrue(still.lines.any { it.startsWith("접근 불가 ${project.repository.name} 아직 볼 수 없어") }, still.text)

        fake.rejection = GitHubUnavailableException("닿지 않는다")
        val failed: Page = client.get(click(page, "step-1-button").location())
        assertTrue("닫기" in failed.text && "권한을 다시 확인했습니다." !in failed.text, failed.text)
    }

    @Test
    @DisplayName("고를 제안이 남은 분석을 첫 화면에 모아 보여 주고 목록에서도 센다. 모두 정했으면 보이지 않는다")
    fun showsUndecidedAnalyses() {
        registerAgent.execute(testAnalyst())
        val project: Project = projects.create(viewer)
        jdbcClient.sql("insert into analysis (id, repo, project_id, issue_number, agent_name, status, created_at, summary) values ('ana_1', ?, ?, 7, 'analyst', 'SUCCEEDED', now(6), '<b>둘로</b> 나눴다')")
            .params(project.repository.name, project.id.value).update()
        jdbcClient.sql("insert into analysis_proposal (analysis_id, proposal_number, instruction, reason, evidence_files) values ('ana_1', 1, '고친다', '이유', '[]')").update()

        val page: Page = client.get("/ui/projects/${project.id.value}")
        assertTrue("제안을 고르거나 질문에 답할 분석이 1개 있습니다." in page.text && "<b>둘로</b> 나눴다" in page.text, page.text)
        assertFalse("<b>" in page.html)
        // 첫 화면에서는 도는 작업보다 먼저 보인다.
        projects.insertTask(project, "RUNNING", issue = 8)
        val home: Page = client.get("/ui/projects")
        val name: String = project.repository.name.substringAfter('/')
        val first: Int = home.lines.indexOf("내 할 일") + 1
        assertTrue(home.lines[first].startsWith("제안 1개를 검토해 주세요 $name #7 제안한 지 "), home.lines[first])
        assertTrue(home.lines.indexOfFirst { it.startsWith("#8 ") } > first, home.text)
        assertTrue("할 일 1건 · 분석 1" in home.lines, home.text)
        assertEquals("/ui/analyses?undecided=true&project=${project.id.value}", home.href("${project.id.value}-proposals"))
        assertEquals("/ui/analyses/ana_1", home.href("ana_1"))

        // 먼저 맡겼어도 나중에 끝난 분석이 아래다. 다른 사람의 것과 보관한 프로젝트의 것은 없다.
        listOf("ana_2" to project, "ana_3" to projects.create(viewer, ProjectState.ARCHIVED), "ana_4" to projects.create(projects.viewer())).forEach { (id, owner) ->
            jdbcClient.sql(
                "insert into analysis (id, repo, project_id, issue_number, agent_name, status, created_at, finished_at) values (?, ?, ?, 9, 'analyst', 'SUCCEEDED', now(6) - interval 3 hour, now(6) + interval 1 second)",
            ).params(id, owner.repository.name, owner.id.value).update()
            jdbcClient.sql("insert into analysis_proposal (analysis_id, proposal_number, instruction, reason, evidence_files) values (?, 1, '고친다', '이유', '[]')").param(id).update()
        }
        val later: Page = client.get("/ui/projects")
        assertTrue(later.html.indexOf("id=\"ana_1\"") in 1..<later.html.indexOf("id=\"ana_2\""))
        assertFalse("ana_3" in later.html || "ana_4" in later.html)
        assertTrue("내 할 일 2건" in later.lines, later.text)

        jdbcClient.sql("update analysis_proposal set decision = 'DISCARDED', decided_at = now(6)").update()
        // 제안 없이 질문만 냈어도 정할 것이다. 카드와 첫 화면과 이슈의 화면이 같은 것을 말한다.
        jdbcClient.sql("delete from analysis_proposal where analysis_id = 'ana_1'").update()
        jdbcClient.sql("update analysis set asks_only = true where id = 'ana_1'").update()
        jdbcClient.sql("insert into analysis_question (analysis_id, question_number, question, options, recommended, reason) values ('ana_1', 1, '무엇으로', '[\"가\",\"나\"]', 1, '이유')").update()
        val asked: Page = client.get("/ui/projects")
        assertTrue(asked.lines.any { it.startsWith("질문에 답해 주세요 $name #7 질문한 지 ") }, asked.text)
        assertTrue("내 할 일 1건" in asked.lines && "할 일 1건 · 분석 1" in asked.lines, asked.text)
        val overview: Page = client.get("/ui/projects/${project.id.value}")
        assertTrue("제안을 고르거나 질문에 답할 분석이 1개 있습니다." in overview.text && "정할 것이 남은 분석" in overview.lines && "답변 필요" in overview.text, overview.text)
        jdbcClient.sql("update analysis set dismissed_at = now(6) where id = 'ana_1'").update()
        assertFalse("질문에 답할 분석" in client.get("/ui/projects/${project.id.value}").text)
    }

    @Test
    @DisplayName("분석의 목록을 프로젝트로 거른다. 번호가 같은 이슈가 있어도 그 프로젝트의 것만 세고 보여 주며, 쪽을 넘기거나 모두 보아도 이어진다")
    fun filtersAnalysesByProject() {
        registerAgent.execute(testAnalyst())
        val shop: Project = projects.create(viewer, name = "octo/shop")
        val blog: Project = projects.create(viewer, name = "octo/blog")
        listOf("shop_1", "shop_2", "shop_3").forEach { analysis(it, shop, issue = 7) }
        repeat(51) { analysis("blog_$it", blog, issue = 7) }
        jdbcClient.sql("update analysis_proposal set decision = 'DISCARDED', decided_at = now(6) where analysis_id = 'shop_3'").update()
        fun shown(page: Page): Set<String> = Regex("id=\"((shop|blog)_\\d+)\"").findAll(page.html).map { it.groupValues[1] }.toSet()

        val all: Page = client.get("/ui/analyses?project=${shop.id.value}")
        assertEquals(setOf("shop_1", "shop_2", "shop_3"), shown(all))
        assertTrue("분석" in all.lines && "octo/shop 모든 프로젝트" in all.lines, all.text)
        assertEquals("/ui/projects/${shop.id.value} /ui/analyses", "${all.href("project")} ${all.href("all-projects")}")
        assertTrue("전체 제안 검토 2" in all.lines, all.text)
        val undecided: Page = client.get(all.href("undecided"))
        assertEquals(setOf("shop_1", "shop_2"), shown(undecided))
        assertEquals("/ui/analyses?project=${shop.id.value} /ui/analyses?undecided=true", "${undecided.href("all")} ${undecided.href("all-projects")}")
        // 제안 없이 질문만 냈어도 센다. 번호가 같아도 다른 프로젝트의 새 분석은 그 답을 기다리는 것을 끝내지 않는다.
        asking("shop_4", shop, issue = 8, minutesAgo = 5)
        analysis("blog_52", blog, issue = 8)
        val asked: Page = client.get(all.href("undecided"))
        assertEquals(setOf("shop_1", "shop_2", "shop_4"), shown(asked))
        assertTrue("전체 제안 검토 3" in asked.lines, asked.text)
        // 프로젝트의 첫 화면에는 몇 개만 있고, 나머지는 그 프로젝트의 정할 것만 모아 본다.
        assertFalse("id=\"more-analyses\"" in client.get("/ui/projects/${shop.id.value}").html)
        val more: String = client.get("/ui/projects/${blog.id.value}").href("more-analyses")
        assertEquals("/ui/analyses?undecided=true&project=${blog.id.value}", more)
        val next: String = client.get(more).href("next")
        assertEquals("$more&page=2", next)
        assertEquals(2, shown(client.get(next)).size)
        assertEquals(more, client.get(next).href("previous"))
        assertFalse("id=\"project\"" in client.get("/ui/analyses").html)

        // 볼 수 없는 프로젝트는 없는 것과 똑같이 답한다.
        val foreign: Project = projects.create(projects.viewer(), name = "secret/vault")
        analysis("ana_secret", foreign, issue = 7)
        val answers: List<String> = listOf(foreign.id.value, MISSING).map { id -> client.get("/ui/analyses?undecided=true&project=$id").let { "${it.response.statusCode()} ${it.html.replace(id, "")}" } }
        assertTrue(answers[0].startsWith("404 ") && "vault" !in answers[0], answers[0])
        assertEquals(answers[1], answers[0])
    }

    @Test
    @DisplayName("분석을 할 수 없는 이유와 갈 곳을 첫 화면, 이슈의 화면, 분석의 목록이 똑같이 말한다. 할 수 있는데 이력이 없으면 이슈를 고르게 한다")
    fun explainsAnalysisReadiness(@Autowired agentResources: AgentResources) {
        val project: Project = projects.create(viewer)
        val base = "/ui/projects/${project.id.value}"
        fake.issues.issues[project.repository.name] = listOf(testIssue(1))
        registerAgent.execute(testAgent())
        fun issue(): Page = client.get("$base/issues/1")
        fun step(): String = client.get(base).line("이슈를 골라")
        fun fact(): String = client.get(base).line("분석 에이전트")
        // 등록한 뒤에 자원의 예산(100달러)이 한 번 실행할 만큼도 안 되게 됐다.
        fun lose(agent: String) = jdbcClient.sql("update agent_version set budget_usd = 90 where agent_name = ?").param(agent).update()
        fun assertReason(reason: String, link: String) {
            assertTrue("이슈를 골라 작업을 맡깁니다. $reason" in step(), step())
            val lists: List<Page> = listOf("/ui/analyses", "/ui/analyses?project=${project.id.value}").map { client.get(it) }
            (lists + issue()).forEach { assertTrue(reason in it.text, it.text) }
            assertEquals(List(4) { link }, lists.map { it.href("next-step") } + issue().href("analysis-blocked-link") + client.get(base).href("step-1-detail"))
        }

        // 맡을 에이전트가 하나도 없으면 고를 칸 대신 이유만 있다.
        assertReason("분석을 맡을 수 있는 에이전트가 없습니다.", "/ui/agents/new")
        assertFalse("id=\"analysis-submit\"" in issue().html || "id=\"analysis-agent\"" in issue().html)
        assertEquals("분석 에이전트 analyst 미등록", fact())

        // 후보는 있지만 기본 분석 에이전트(analyst)는 아직 없다. 화면에서는 골라 맡긴다.
        registerAgent.execute(testAnalyst(name = "another"))
        val missing = "기본 분석 에이전트(analyst)를 등록하지 않아 이슈의 /ade 분석 댓글은 맡을 수 없습니다."
        assertTrue("이슈를 골라 작업이나 분석을 맡깁니다. $missing 화면에서는 에이전트를 골라" in step(), step())
        assertTrue("$missing 여기에서는 에이전트를 골라 맡길 수 있습니다." in issue().text, issue().text)
        PageForm(issue(), "analysis-submit").let { assertEquals("false |another", "${it.isDisabled} ${it.choices("agent").joinToString("|")}") }
        val history: Page = client.get("/ui/analyses?project=${project.id.value}")
        assertTrue("아직 분석한 이슈가 없습니다. 분석할 이슈를 고릅니다." in history.text && missing in history.lines, history.text)
        assertEquals("$base/issues", history.href("next-step"))

        // 서버의 기본값이 맡는다.
        registerAgent.execute(testAnalyst())
        assertEquals("분석 에이전트 analyst 서버 기본값", fact())
        assertEquals("이슈를 골라 작업이나 분석을 맡깁니다.", step())
        assertFalse("id=\"analysis-agent-hint\"" in issue().html)

        // 기본 분석 에이전트만 맡지 못한다. 골라 두지 않고 그렇다고 적는다.
        lose("analyst")
        val stuck: Page = issue()
        assertTrue("analyst (기본, 예산 부족)" in stuck.text && "댓글로 요청한 작업은 실행할 수 없습니다." in stuck.text, stuck.text)
        assertEquals("", PageForm(stuck, "analysis-submit").fields["agent"])
        assertEquals("분석 에이전트 analyst 예산 부족", fact())
        agentResources.without("anthropic-key") { assertEquals("분석 에이전트 analyst 자원 없음", fact()) }
        // 맡을 수 없는 이슈에서는 에이전트를 고르라고 하지 않는다.
        fake.issues.issues[project.repository.name] = listOf(testIssue(1, association = "NONE"))
        issue().let { assertTrue("권한이 없는 사람이 쓴 이슈라" in it.text && "여기에서는 에이전트를 골라" !in it.text, it.text) }
        fake.issues.issues[project.repository.name] = listOf(testIssue(1))
        assertEquals(null, stuck.lines.find { "맡을 수 있는 에이전트가 없습니다." in it })
        lose("another")
        assertReason("분석을 맡을 에이전트가 쓸 자원의 남은 예산이 한 번 실행할 만큼 안 됩니다.", "/ui/agents")
        agentResources.without("anthropic-key") { assertReason("분석을 맡을 에이전트가 쓸 자원이 없습니다.", "/ui/agents") }
        assertTrue(PageForm(issue(), "analysis-submit").isDisabled)

        // 프로젝트가 멈췄으면 그 이유가 먼저다.
        jdbcClient.sql("update project set state = 'PAUSED' where id = ?").param(project.id.value).update()
        listOf("/ui/analyses?project=${project.id.value}", "/ui/analyses", "$base/issues/1").map { client.get(it) }.forEach { assertTrue("프로젝트를 멈춰 두어 맡길 수 없습니다." in it.text, it.text) }
        assertEquals(base, issue().href("analysis-blocked-link"))
        assertTrue("정할 것이 남은 분석이 없습니다." in client.get("/ui/analyses?undecided=true&project=${project.id.value}").text)
    }

    @Test
    @DisplayName("작업을 맡을 에이전트가 없어도 분석은 할 수 있으면 분석을 맡기라고 한다")
    fun offersAnalysisOnly() {
        registerAgent.execute(testAnalyst())
        val project: Project = projects.create(viewer)
        val lines: List<String> = client.get("/ui/projects/${project.id.value}").lines.let { it.drop(it.indexOf("다음 단계") + 1).take(4) }
        assertEquals(listOf("작업을 맡을 수 있는 에이전트가 없습니다.", "에이전트 추가", "이슈를 골라 분석을 맡깁니다.", "이슈 보기"), lines)
        fake.issues.issues[project.repository.name] = listOf(testIssue(1))
        val page: Page = client.get("/ui/projects/${project.id.value}/issues/1")
        assertEquals(listOf(true, false), listOf("task-submit", "analysis-submit").map { PageForm(page, it).isDisabled })
    }

    @Test
    @DisplayName("기본 에이전트가 자원을 잃어도 이어 맡을 에이전트가 있으면 그대로 맡긴다. 없으면 실행할 수 없다고 적는다")
    fun marksStuckTaskAgent(@Autowired agentResources: AgentResources) {
        registerAgent.execute(testCodex(name = "other"))
        registerAgent.execute(testAgent(fallback = "other"))
        val project: Project = projects.create(viewer)
        fake.issues.issues[project.repository.name] = listOf(testIssue(1))
        fun agent(): String? = PageForm(client.get("/ui/projects/${project.id.value}/issues/1"), "task-submit").fields["agent"]
        fun list(): Page = client.get("/ui/projects/${project.id.value}/issues")
        agentResources.without("claude-main", "anthropic-key") {
            assertEquals("kotlin-backend", agent())
            assertTrue("id=\"submit-1\"" in list().html)

            jdbcClient.sql("update agent_version set fallback = null where agent_name = 'kotlin-backend'").update()
            assertEquals("", agent())
            assertTrue("기본 에이전트(kotlin-backend)가 쓸 자원이 없어 이슈의 /ade 댓글로 요청한 작업은 실행할 수 없습니다." in client.get("/ui/projects/${project.id.value}").text)
            // 이슈의 목록에서도 바로 맡기지 않는다. 까닭은 다른 화면과 같다.
            assertFalse("id=\"submit-1\"" in list().html)
            assertTrue("기본 에이전트(kotlin-backend)가 쓸 자원이 없어 여기에서 바로 맡길 수 없습니다. 이슈를 열어 에이전트를 고릅니다." in list().text, list().text)
        }
        jdbcClient.sql("delete from agent_version where agent_name = 'kotlin-backend'").update()
        jdbcClient.sql("delete from agent where name = 'kotlin-backend'").update()
        assertTrue("기본 에이전트(kotlin-backend)를 등록하지 않아 여기에서 바로 맡길 수 없습니다." in list().text, list().text)
        registerAgent.execute(testAgent(allowedTools = listOf("Read")))
        assertTrue("기본 에이전트(kotlin-backend)에 코드를 고칠 도구가 없어 여기에서 바로 맡길 수 없습니다." in list().text, list().text)
        assertTrue("kotlin-backend 읽기 전용" in client.get("/ui/projects/${project.id.value}").text)
    }

    @Test
    @DisplayName("쓸 자원의 예산을 다 썼으면 자원이 없는 것과 갈라 무엇을 고칠지 말한다. 돌고 있는 일이 맡아 둔 금액은 돌아오므로 다 쓴 것으로 보지 않는다")
    fun explainsOverResource() {
        val project: Project = projects.create(viewer)
        val base = "/ui/projects/${project.id.value}"
        fake.issues.issues[project.repository.name] = listOf(testIssue(1))
        registerAgent.execute(testAgent())
        registerAgent.execute(testAnalyst())
        fun issue(): Page = client.get("$base/issues/1")
        fun canAnalyze(): Boolean = !PageForm(issue(), "analysis-submit").isDisabled

        // 예산 100달러 가운데 99달러를 돌고 있는 분석이 맡아 두었다.
        analysis("ana_1", project, issue = 7)
        jdbcClient.sql("update analysis set status = 'RUNNING', resource_name = 'anthropic-key', reserved_usd = 99 where id = 'ana_1'").update()
        assertTrue(canAnalyze())
        jdbcClient.sql("update analysis set status = 'SUCCEEDED', reserved_usd = null, charged_usd = 98.8 where id = 'ana_1'").update()
        assertTrue(canAnalyze())

        jdbcClient.sql("update analysis set charged_usd = 98.81 where id = 'ana_1'").update()
        val reason = "분석을 맡을 에이전트가 쓸 자원의 남은 예산이 한 번 실행할 만큼 안 됩니다. 서버의 설정(ade.resources)에서 budget-usd를 고치고 서버를 다시 켭니다."
        assertFalse(canAnalyze())
        listOf(issue(), client.get(base)).forEach { assertTrue(reason in it.text && "쓸 자원이 없" !in it.text, it.text) }
        assertEquals("/ui/agents", issue().href("analysis-blocked-link"))
        assertEquals("분석 에이전트 analyst 예산 부족", client.get(base).line("분석 에이전트"))

        // 비용 상한이 낮은 다른 에이전트는 남은 예산으로 실행할 수 있다.
        registerAgent.execute(testAnalyst(name = "another", budgetUsd = BigDecimal("0.5")))
        issue().let { assertTrue("analyst (기본, 예산 부족)" in it.text && "기본 분석 에이전트(analyst)가 쓸 자원의 예산이 모자라 이슈의 /ade 분석 댓글로 요청한 작업은 실행할 수 없습니다." in it.text, it.text) }
        assertTrue(canAnalyze())
    }

    @Test
    @ExtendWith(WithoutSubscription::class)
    @DisplayName("작업은 작업 하나의 상한까지만 쓰므로, 에이전트의 상한이 커도 남은 예산으로 실행할 수 있으면 막지 않는다")
    fun judgesTaskWithReducedBudget(@Autowired workReadinessReader: WorkReadinessReader) {
        registerAgent.execute(testAnalyst())
        val project: Project = projects.create(viewer)
        fun obstacle(): WorkObstacle? = workReadinessReader.read(project, AgentWork.TASK).obstacle
        analysis("ana_1", project, issue = 7)
        fun charge(usd: String) = jdbcClient.sql("update analysis set status = 'SUCCEEDED', resource_name = 'anthropic-key', charged_usd = ? where id = 'ana_1'").param(BigDecimal(usd)).update()
        registerAgent.execute(testAgent(budgetUsd = BigDecimal(20)))
        // 예산 100달러 가운데 80달러를 썼다. 작업의 상한이 5달러라 6달러만 예약한다.
        charge("80")
        assertEquals(null, obstacle())
        charge("94.01")
        assertEquals(WorkObstacle.RESOURCE_OVER, obstacle())

        // 등록한 뒤에 자원의 예산이 에이전트의 상한보다 작아졌다.
        charge("80")
        jdbcClient.sql("update agent_version set budget_usd = 90 where agent_name = 'kotlin-backend'").update()
        assertEquals(null, obstacle())
    }

    @Test
    @DisplayName("모든 프로젝트에 분석이 하나도 없으면, 일을 맡는 프로젝트 몇 개의 이슈로 보내거나 저장소를 가져오게 한다")
    fun startsFromEmptyAnalyses() {
        fun empty(): Page = client.get("/ui/analyses")
        registerAgent.execute(testAnalyst())
        projects.create(viewer, ProjectState.ARCHIVED)
        assertEquals("/ui/projects/import", empty().href("next-step"))
        val draft: Project = projects.create(viewer, ProjectState.DRAFT)
        assertEquals("/ui/projects/${draft.id.value}/settings", empty().href("next-step"))
        projects.create(viewer, ProjectState.PAUSED)
        assertTrue("일을 맡는 프로젝트가 없어 맡길 수 없습니다." in empty().text, empty().text)
        assertEquals("/ui/projects", empty().href("next-step"))

        val ready: Project = projects.create(viewer, name = "octo/<b>shop</b>")
        val page: Page = empty()
        assertTrue("프로젝트를 골라 분석할 이슈를 고릅니다." in page.text && "octo/<b>shop</b>" in page.lines, page.text)
        assertEquals("/ui/projects/${ready.id.value}/issues", page.href("issues-1"))
        assertFalse("<b>" in page.html || "id=\"issues-2\"" in page.html || "id=\"next-step\"" in page.html)
        repeat(5) { projects.create(viewer) }
        assertTrue("id=\"issues-5\"" in empty().html && "id=\"issues-6\"" !in empty().html)
        assertEquals("/ui/projects", empty().href("next-step"))
    }

    @Test
    @DisplayName("이슈의 목록에 마지막 분석과 함께 모두 몇 개이고 몇 개에 정할 것이 남았는지 보여 준다. 센 분석을 more에서 또 세지 않는다")
    fun countsAnalysesOnIssues() {
        registerAgent.execute(testAnalyst())
        val project: Project = projects.create(viewer)
        val other: Project = projects.create(viewer)
        val base = "/ui/projects/${project.id.value}/issues"
        fake.issues.issues[project.repository.name] = (1..3).map { testIssue(it) }
        listOf("ana_1", "ana_2", "ana_3").forEachIndexed { index, id -> analysis(id, project, issue = 1, minutesAgo = 9 - index) }
        analysis("ana_other", other, issue = 1)
        repeat(4) { projects.insertTask(project, "FAILED", issue = 2) }
        analysis("ana_4", project, issue = 2)
        // 마지막 분석은 모두 정했고 앞의 둘에 남아 있다.
        jdbcClient.sql("update analysis_proposal set decision = 'DISCARDED', decided_at = now(6) where analysis_id in ('ana_3', 'ana_4')").update()

        val page: Page = client.get(base)

        val row: String = page.lines.subList(page.lines.indexOfFirst { it.startsWith("#1 ") }, page.lines.indexOfFirst { it.startsWith("#2 ") }).joinToString(" ")
        assertTrue("분석 검토 완료 분석 3개 정할 것 2개" in row && "외 " !in row, row)
        assertEquals("/ui/analyses/ana_3 $base/1#analyses", "${page.href("ana_3")} ${page.href("analyses-1")}")
        assertTrue("id=\"analyses\"" in client.get("$base/1").html)
        // 작업이 많아도 마지막 분석이 보이고, 하나뿐이면 수를 적지 않는다.
        assertEquals("/ui/analyses/ana_4", page.href("ana_4"))
        assertTrue("외 2개" in page.lines.drop(page.lines.indexOfFirst { it.startsWith("#2 ") }).joinToString(" ").substringBefore("#3 "), page.text)
        assertFalse("id=\"analyses-2\"" in page.html || "ana_other" in page.html)
        jdbcClient.sql("update analysis_proposal set decision = 'DISCARDED', decided_at = now(6)").update()
        assertFalse(client.get(base).text.let { "Needs decision" in it || "정할 것" in it })

        // 제안 없이 질문만 낸 분석도 정할 것이다. 뒤에 한 분석이 실패했으면 아직 답을 기다린다.
        asking("ana_5", project, issue = 3, minutesAgo = 5)
        analysis("ana_6", project, issue = 3)
        jdbcClient.sql("delete from analysis_proposal where analysis_id = 'ana_6'").update()
        jdbcClient.sql("update analysis set status = 'FAILED' where id = 'ana_6'").update()
        assertEquals(1, client.get(base).text.split("분석 2개 정할 것 1개").size - 1, client.get(base).text)
        jdbcClient.sql("update analysis set dismissed_at = now(6) where id = 'ana_5'").update()
        assertFalse("정할 것" in client.get(base).text)
    }

    @Test
    @DisplayName("그사이 바뀌어 거절되면 첫 화면에 이유를 보여 준다. 주소에 적힌 모르는 코드는 보여 주지 않는다")
    fun showsRejectedChange() {
        val project: Project = projects.create(viewer)
        fake.rejection = ProjectChangedException()

        val rejected: Page = click(client.get("/ui/projects/${project.id.value}"), "pause")

        assertEquals("/ui/projects/${project.id.value}?error=ADE-056", rejected.location())
        assertTrue("그사이 프로젝트가 바뀌었습니다." in client.get(rejected.location()).text)
        assertFalse("role=\"alert\"" in client.get("/ui/projects/${project.id.value}?error=%3Cb%3E").html)
    }

    @Test
    @DisplayName("설치와 저장소를 골라 가져온다. 새로 가져온 것은 설정으로, 이미 가져온 것은 그 프로젝트로 간다")
    fun importsRepository() {
        assertTrue("연결한 GitHub 계정이 없습니다" in client.get("/ui/projects/import").text)

        val project: Project = projects.create(viewer, ProjectState.DRAFT)
        fake.installations = listOf(installation(11, "stopped", InstallationStatus.SUSPENDED), installation(12, "octo"), installation(13, "gone", InstallationStatus.REMOVED))
        fake.candidates = listOf(
            candidate(21, "octo/new"), candidate(22, "octo/not-admin", isAdmin = false), candidate(23, "octo/taken", isTaken = true), candidate(24, "octo/<i>mine</i>", projectId = project.id),
        )
        fake.hasNextCandidates = true
        val page: Page = client.get("/ui/projects/import?q=%EC%9D%B4%26a")
        assertEquals("GetRepositoryCandidates 12 이&a 1", fake.calls.last())
        assertFalse("gone" in page.text || "<i>" in page.html)
        assertEquals("/ui/projects/import?installation=12&q=%EC%9D%B4%26a&page=2", page.href("next"))
        assertEquals("https://github.com/octo/not-admin/settings", page.href("settings-22"))
        assertTrue("다른 곳에서 이미 등록했습니다." in page.line("octo/taken"))
        assertEquals("/ui/projects/${project.id.value}", page.href("open-24"))
        listOf(22, 23, 24).forEach { assertFalse("id=\"import-$it\"" in page.html) }

        fake.registration = ProjectRegistration(project, created = true)
        assertEquals("/ui/projects/${project.id.value}/settings", click(page, "import-21").location())
        assertEquals("RegisterProject 12 21", fake.calls.last())
        fake.registration = ProjectRegistration(project, created = false)
        assertEquals("/ui/projects/${project.id.value}", click(page, "import-21").location())
        fake.rejection = RepositoryNotRegistrableException()
        val rejected: Page = click(page, "import-21")
        assertEquals("/ui/projects/import?installation=12&error=ADE-062", rejected.location())
        assertTrue("등록할 수 없는 저장소입니다." in client.get(rejected.location()).text)

        assertTrue("App이 멈춰 있습니다" in client.get(page.href("installation-11")).text)
        assertTrue("고른 계정을 찾을 수 없습니다." in client.get("/ui/projects/import?installation=99").text)
        fake.rejection = GitHubUnavailableException("끊김")
        val failed: Page = client.get("/ui/projects/import")
        assertEquals(200, failed.response.statusCode())
        assertTrue("GitHub에 닿지 않거나" in failed.text)
        assertFalse("끊김" in failed.html)
    }

    @Test
    @DisplayName("새 프로젝트는 저장소를 읽은 제안을 보여 주고 시작하기 한 번으로 저장과 확인을 맡긴다. 고치면 고친 대로 하고 빈 칸은 저장하지 않는다")
    fun savesSettings() {
        val project: Project = projects.create(viewer, ProjectState.DRAFT)
        fake.profiles = mapOf("node" to AgentRuntime("ade-agent", "mise install node", setOf("registry.npmjs.org")))
        fake.suggestion = SettingsSuggestion(
            ProjectSettings("develop", null, null, "node", listOf(Check(listOf("auth", "order"), "npm test\nnpm run <lint>", Duration.ofSeconds(90), listOf("libs")))), listOf("package.json이 있습니다."),
            AgentRuntime("ade-agent", "mise install node", setOf("registry.npmjs.org")),
        )
        val page: Page = client.get("/ui/projects/${project.id.value}/settings")
        // 무엇을 실행하고 어디에 연결하는지 누르기 전에 보여 준다. 고치는 칸은 접어 둔다.
        assertTrue(listOf("package.json이 있습니다.", "mise install node", "auth, order, 1.5분", "허용 주소 registry.npmjs.org").all { it in page.text }, page.text)
        assertTrue(page.lines.any { it.startsWith("시작 격리한 컨테이너에서") } && isFolded(page, "edit"), page.text)
        assertFalse("<lint>" in page.html)
        val form = PageForm(page, "save")
        assertEquals("develop node auth\norder npm test\nnpm run <lint> 1.5 libs", listOf("baseBranch", "setupProfile", "check-0-paths", "check-0-command", "check-0-minutes", "check-0-dependsOn").joinToString(" ") { form.fields.getValue(it) })

        val saved: Page = click(page, "save", "agent" to "kotlin-backend", "check-2-paths" to ".", "check-2-command" to "make check")

        assertEquals("/ui/projects/${project.id.value}", saved.location())
        assertEquals(listOf("SaveProjectSettings 0", "StartVerification rev_first true"), fake.calls.takeLast(2))
        val settings: ProjectSettings = checkNotNull(fake.saved)
        assertEquals("develop kotlin-backend null node", listOf(settings.baseBranch, settings.agent, settings.analyst, settings.setupProfile).joinToString(" "))
        assertEquals(
            listOf("[auth, order] npm test\nnpm run <lint> PT1M30S [libs]", "[.] make check PT15M []"), settings.checks.map { "${it.paths} ${it.command} ${it.timeLimit} ${it.dependsOn}" },
        )
    }

    @Test
    @DisplayName("검증 명령이 없으면 검증 없이 열겠다고 골라야 저장한다. 테스트가 없는 저장소의 제안에는 골라져 있다")
    fun asksBeforeUnverified() {
        val project: Project = projects.create(viewer, ProjectState.DRAFT)
        val url = "/ui/projects/${project.id.value}/settings"
        fake.rejection = GitHubUnavailableException("끊김")
        val rejected: Page = click(client.get(url), "save")
        assertEquals(422, rejected.response.statusCode())
        assertTrue("검증 명령을 적습니다." in rejected.text)
        assertFalse(fake.calls.any { it.startsWith("SaveProjectSettings") })

        fake.suggestion = SettingsSuggestion(ProjectSettings("main", null, null, null, emptyList()), listOf("실행할 테스트를 찾지 못했습니다."), AgentRuntime("ade-agent"))
        assertEquals("/ui/projects/${project.id.value}", click(client.get(url), "save").location())
        assertEquals(emptyList<Check>(), fake.saved?.checks)
    }

    @Test
    @DisplayName("설정이 거절되면 적은 값을 두고 이유를 보여 준다")
    fun keepsRejectedSettings() {
        val project: Project = projects.create(viewer, ProjectState.DRAFT)
        val page: Page = client.get("/ui/projects/${project.id.value}/settings")
        listOf(
            arrayOf("check-0-paths" to "", "check-0-command" to "make <b>") to "검증 1: 경로를 적습니다.",
            arrayOf("check-0-paths" to "../x", "check-0-command" to "make <b>") to "검증 1: 저장소 안의 경로를",
            arrayOf("check-0-paths" to ".", "check-0-command" to "make <b>", "check-0-minutes" to "0") to "검증 1: 제한 시간은",
        ).forEach { (changes, reason) ->
            val rejected: Page = click(page, "save", *changes)
            assertEquals(422, rejected.response.statusCode())
            assertTrue(reason in rejected.text, rejected.text)
            assertEquals("make <b>", PageForm(rejected, "save").fields["check-0-command"])
            assertFalse("<b>" in rejected.html)
        }
        fake.rejection = SettingsRejectedException("없는 branch입니다.")
        assertFalse(isFolded(click(page, "save", "baseBranch" to "none"), "edit"))
        fake.rejection = SettingsRejectedException("없는 branch입니다.")
        assertTrue("없는 branch입니다." in click(page, "save", "baseBranch" to "none").text)

        // 적는 사이에 막혔다. 저장할 수는 없어도 적은 값은 남는다.
        jdbcClient.sql("update project set state = 'BLOCKED' where id = ?").param(project.id.value).update()
        fake.rejection = ProjectChangedException()
        val locked = PageForm(click(page, "save", "check-0-paths" to ".", "check-0-command" to "make check"), "save")
        assertEquals("true make check", "${locked.isDisabled} ${locked.fields["check-0-command"]}")
    }

    @Test
    @DisplayName("제안을 다시 받아도 고른 에이전트는 그대로 두고, 확인하는 중이어도 스스로 새로 고치지 않는다. 다른 branch도 읽을 수 있다")
    fun keepsAgentOnSuggestion() {
        val project: Project = projects.create(viewer)
        val revision: ProjectRevision = projects.addRevision(project, agent = "kotlin-backend", baseBranch = "develop")
        fake.verification = verification(revision, VerificationStatus.RUNNING)
        fake.suggestion = SettingsSuggestion(ProjectSettings("release", null, null, null, listOf(Check(listOf("."), "npm test", Duration.ofMinutes(5)))), emptyList(), AgentRuntime("ade-agent"))
        val url = "/ui/projects/${project.id.value}/settings"

        val page: Page = client.get("$url?suggest=true&branch=release")
        assertEquals("SuggestProjectSettings release", fake.calls.last())
        assertTrue("name=\"branch\"" in page.html)
        assertEquals("$url#verification", click(page, "save").location())
        assertEquals("release kotlin-backend npm test", PageForm(page, "save").fields.let { "${it["baseBranch"]} ${it["agent"]} ${it["check-0-command"]}" })
        assertTrue("refresh.js" in client.get(url).html)
        fake.rejection = GitHubUnavailableException("끊김")
        assertTrue("GitHub에 닿지 않거나" in client.get("$url?suggest=true").text)
        // 모르는 오류여도 직접 적을 수 있게 화면은 연다.
        fake.rejection = IllegalStateException("비밀")
        val failed: Page = client.get("$url?suggest=true")
        assertTrue(failed.response.statusCode() == 200 && "비밀" !in failed.html)
        assertFalse("refresh.js" in failed.html)
        assertTrue("저장소를 읽지 못해" in failed.text && !isFolded(failed, "edit"))
    }

    @Test
    @DisplayName("저장한 설정은 실행할 명령을 보여 주고 확인한다. 통과하면 저절로 시작하고, 시작하지 못했으면 버튼을 보여 준다")
    fun verifiesAndActivates() {
        val project: Project = projects.create(viewer, ProjectState.DRAFT)
        val revision: ProjectRevision = projects.addRevision(project, command = "make <check>")
        val url = "/ui/projects/${project.id.value}/settings"
        val saved: Page = client.get(url)
        assertTrue("make <check>" in saved.text && "허용 주소" in saved.text, saved.text)
        assertFalse("id=\"activate\"" in saved.html)
        assertEquals("$url#verification", click(saved, "verify").location())
        assertEquals("StartVerification ${revision.id.value} true", fake.calls.last())

        fake.verification = verification(revision, VerificationStatus.RUNNING)
        assertFalse("통과하면 바로" in client.get(url).text)
        fake.verification = verification(revision, VerificationStatus.RUNNING, activateBy = viewer.userId)
        val running: Page = client.get(url)
        assertTrue("통과하면 바로 이 설정으로 일하기 시작합니다." in running.text)
        assertFalse("id=\"verify\"" in running.html || "id=\"activate\"" in running.html)
        click(running, "cancel")
        assertEquals("CancelVerification ver_1", fake.calls.last())

        fake.verification = verification(revision, VerificationStatus.FAILED, "exit 1\n<script>")
        val failed: Page = client.get(url)
        assertTrue(failed.lines.any { it.startsWith("실패 방금") } && "exit 1" in failed.text, failed.text)
        assertFalse("<script>" in failed.html.substringAfter("<main"))
        assertFalse("id=\"activate\"" in failed.html)

        fake.verification = verification(revision, VerificationStatus.SUCCEEDED)
        val passed: Page = client.get(url)
        fake.rejection = RevisionNotVerifiedException()
        assertTrue(click(passed, "activate").location().startsWith("$url?error=ADE-059"))
        assertEquals("/ui/projects/${project.id.value}", click(passed, "activate").location())
        // addRevision이 version을 하나 올렸다.
        assertEquals("ActivateProject ${revision.id.value} 1", fake.calls.last())
    }

    @Test
    @DisplayName("멈춘 동안에는 새 설정이 확인을 통과해도 쓰던 설정이 적용 중이라고 보이고, 버튼마다 어느 버전으로 시작하는지 적혀 있다")
    fun showsWhichSettingsApply() {
        val project: Project = projects.create(viewer, ProjectState.PAUSED)
        val home = "/ui/projects/${project.id.value}"
        assertTrue("v1로 다시 시작" in client.get(home).text)
        assertEquals("멈춰 있습니다. 적용 중인 설정은 v1입니다.", client.get("$home/settings").line("멈춰"))

        val latest: ProjectRevision = projects.addRevision(project, agent = "kotlin-backend", baseBranch = "develop", command = "make <check>")
        fake.verification = verification(latest, VerificationStatus.RUNNING, activateBy = viewer.userId)
        val running: Page = client.get("$home/settings")
        assertTrue("멈춘 동안에는 통과해도 이 설정을 쓰지 않습니다. 통과하면 v2 적용하고 시작 버튼이 나옵니다. 그전에 v1 설정으로 다시 시작하면" in running.text, running.text)
        // 멈추기 전에 "통과하면 적용"으로 맡긴 것은 다시 시작한 뒤에 통과하면 바뀐다.
        assertTrue("다만 그전에 v1 설정으로 다시 시작하면, 통과할 때 v2 설정으로 바뀝니다. 달라진 것: 기준 브랜치, 작업 에이전트, 검증." in client.get(home).text)
        fake.verification = verification(latest, VerificationStatus.RUNNING)
        assertTrue("통과해도 저절로 바꾸지 않습니다. 달라진 것: 기준 브랜치, 작업 에이전트, 검증." in client.get(home).text)

        fake.verification = verification(latest, VerificationStatus.SUCCEEDED)
        val settings: Page = client.get("$home/settings")
        assertEquals("멈춰 있습니다. 적용 중인 설정은 v1입니다. 새로 저장한 v2 설정은 아직 쓰지 않습니다.", settings.line("멈춰"))
        assertTrue("설정 v2 적용 전" in settings.lines && settings.lines.any { it.endsWith("설정 지금 (v1) 새 설정 (v2)") }, settings.text)
        assertEquals("기준 브랜치 main develop", settings.lines.first { it.startsWith("기준 브랜치 main") })
        assertEquals("작업 에이전트 서버 기본값 (kotlin-backend) kotlin-backend", settings.lines.first { it.startsWith("작업 에이전트 ") })
        assertEquals("검증 ./gradlew test 저장소 전체, 5분 make <check> 저장소 전체, 5분", settings.lines.first { it.startsWith("검증 ./") })
        assertFalse("<check>" in settings.html || settings.lines.any { it.startsWith("이미지 ade-agent ade-agent") })
        assertTrue("통과해도 멈춘 채로 두고" in settings.text)

        // 멈춘 동안 저장하거나 확인하면, 다시 시작한 뒤에도 저절로 바꾸지 않는다.
        click(settings, "save")
        assertTrue(fake.calls.last().startsWith("StartVerification") && fake.calls.last().endsWith("false"), fake.calls.toString())

        // 누른 버튼에 적힌 버전으로 시작한다.
        val overview: Page = client.get(home)
        assertTrue("v1로 다시 시작" in overview.text && "v2 적용하고 시작" in overview.text, overview.text)
        assertEquals(home, click(overview, "step-2-button").location())
        assertEquals("ActivateProject ${latest.id.value} ${project.version + 1}", fake.calls.last())
        click(overview, "step-1-button")
        assertEquals("ResumeProject ${project.version + 1}", fake.calls.last())
    }

    @Test
    @DisplayName("일하는 중에 새 설정을 저장하면 언제 바뀌는지 상태마다 사실대로 말한다")
    fun explainsNewSettingsWhileWorking() {
        val project: Project = projects.create(viewer)
        val latest: ProjectRevision = projects.addRevision(project)
        val home = "/ui/projects/${project.id.value}"
        fun shows(verification: ProjectVerification?, vararg expected: String) {
            fake.verification = verification
            val text: String = client.get(home).text + client.get("$home/settings").text
            expected.forEach { assertTrue(it in text, "$it\n$text") }
        }
        shows(null, "v2 설정은 확인하지 않아 쓰지 않습니다. 지금은 v1 설정으로 일합니다. 달라진 것은 없습니다.", "v1에서 달라진 것이 없습니다.", "확인하고 적용", "그때까지 v1 설정으로 일합니다.")
        shows(verification(latest, VerificationStatus.RUNNING, activateBy = viewer.userId), "v2 설정을 확인하고 있습니다. 통과하면 바로 바꿉니다. 그때까지 v1 설정으로 일합니다.", "통과하면 바로 이 설정으로 바꿉니다.")
        shows(verification(latest, VerificationStatus.RUNNING), "통과해도 저절로 바꾸지 않습니다. 지금은 v1 설정으로 일합니다.", "통과한 뒤에 v2 적용 버튼을 눌러야 이 설정을 씁니다.")
        shows(verification(latest, VerificationStatus.FAILED, "exit 1"), "v2 설정이 확인을 통과하지 못해 쓰지 않습니다.")
        shows(verification(latest, VerificationStatus.SUCCEEDED), "v2 설정이 확인을 통과했지만 아직 쓰지 않습니다.", "확인을 통과했습니다. v2 적용 버튼을 눌러야 이 설정을 씁니다.")
    }

    @Test
    @DisplayName("있는 검증만 보이고 새 검증의 칸은 접혀 있다. 더해도 있던 검증은 그대로고, 접어 둔 칸의 값은 접은 채로도 보인다")
    fun foldsRareSettings() {
        val project: Project = projects.create(viewer)
        fake.profiles = mapOf("node" to AgentRuntime("ade-agent", "mise install node"))
        fake.suggestion = SettingsSuggestion(ProjectSettings("main", null, null, "node", listOf(Check(listOf("."), "npm test", Duration.ofMinutes(5)))), emptyList(), AgentRuntime("ade-agent"))
        val url = "/ui/projects/${project.id.value}/settings"

        val page: Page = client.get(url)
        assertTrue(isFolded(page, "add-check") && isFolded(page, "add-check-2") && isFolded(page, "advanced"))
        assertEquals(listOf("./gradlew test", "", ""), PageForm(page, "save").fields.let { fields -> List(3) { fields.getValue("check-$it-command") } })
        click(page, "save")
        assertEquals(listOf("./gradlew test"), fake.saved?.checks?.map { it.command })
        click(page, "save", "check-1-paths" to "web", "check-1-command" to "npm test")
        assertEquals(listOf("./gradlew test", "npm test"), fake.saved?.checks?.map { it.command })
        assertTrue("고급 설정 (준비 방법: node)" in client.get("$url?suggest=true").text)

        // 접어 둔 칸의 값이 틀렸어도 browser가 말없이 막지 않고 서버가 이유를 말한다. 아주 작은 수에도 멈추지 않는다.
        listOf("0", "-1", "열", "1e-99999999", "1e99999999").forEach { minutes ->
            val refused: Page = click(page, "save", "check-1-paths" to "web", "check-1-command" to "npm test", "check-1-minutes" to minutes)
            assertEquals("422 true", "${refused.response.statusCode()} ${"제한 시간은 0보다 크고" in refused.text}", minutes)
        }

        // 거절된 이유가 접어 둔 칸에 있을 수 있어 편다. 적은 검증은 더하는 칸이 아니라 위에 보인다.
        fake.rejection = SettingsRejectedException("고른 Setup profile이 서버에 없습니다.")
        val rejected: Page = click(page, "save", "analyst" to "analyst", "check-1-paths" to "web", "check-1-command" to "npm test")
        assertFalse(isFolded(rejected, "advanced"))
        assertTrue(rejected.html.indexOf("npm test") in 1..<rejected.html.indexOf("id=\"add-check\""))
        assertTrue("고급 설정 (분석 에이전트: analyst)" in rejected.text)

        // 검증이 하나도 없으면 첫 칸은 열려 있다.
        val empty: Page = click(page, "save", "check-0-paths" to "", "check-0-command" to "")
        assertEquals(422, empty.response.statusCode())
        assertTrue(!isFolded(empty, "add-check") && isFolded(empty, "add-check-2"))
    }

    @Test
    @DisplayName("고칠 수 없는 상태면 설정의 칸 대신 이유를 보여 준다")
    fun locksSettings() {
        mapOf(ProjectState.VERIFYING to "먼저 '취소'를 누릅니다", ProjectState.BLOCKED to "권한이 없어", ProjectState.ARCHIVED to "'복원'을 누릅니다").forEach { (state, reason) ->
            val page: Page = client.get("/ui/projects/${projects.create(viewer, state).id.value}/settings")
            assertTrue(reason in page.text, page.text)
            assertFalse("id=\"save\"" in page.html)
        }
        val ready: Project = projects.create(viewer)
        click(client.get("/ui/projects/${ready.id.value}/settings"), "archive")
        assertEquals("ArchiveProject ${ready.version}", fake.calls.last())
    }

    @Test
    @DisplayName("다른 사람의 프로젝트는 없는 것과 똑같이 답하고 아무것도 바꾸지 않는다")
    fun hidesForeignProjects() {
        registerAgent.execute(testAgent())
        val foreign: Project = projects.create(projects.viewer(), name = "secret/vault")
        projects.insertTask(foreign, "QUEUED")
        fake.issues.issues["secret/vault"] = listOf(testIssue(1, "비밀"))
        val gets: List<String> = listOf("", "/issues", "/issues/1", "/tasks", "/pulls", "/triage", "/auto-merge", "/settings", "/settings?suggest=true")
        val posts: Map<String, String> = mapOf(
            "/pause" to "version=0", "/resume" to "version=0", "/archive" to "version=0", "/restore" to "", "/recheck" to "", "/settings" to "version=0&baseBranch=main", "/verifications" to "revisionId=x",
            "/auto-merge" to "version=0&reviewer=&method=MERGE&maxFiles=1&maxLines=1&protectedPaths=", "/auto-merge/mode" to "mode=REVIEW", "/auto-merge/paths" to "version=0", "/triage" to "mode=TRIAGE",
            "/verifications/ver_1/cancel" to "", "/activate" to "revisionId=x&version=0", "/issues/1/tasks" to "key=k&agent=kotlin-backend", "/issues/1/analyses" to "key=k&agent=analyst",
        )
        fun answers(id: String): List<String> = gets.map { client.get("/ui/projects/$id$it") }.plus(posts.map { (path, body) -> post("/ui/projects/$id$path", body) }).map {
            assertEquals(404, it.response.statusCode(), it.response.uri().path)
            it.html.replace(id, "")
        }

        val answers: List<String> = answers(foreign.id.value)

        assertEquals(answers(MISSING), answers)
        assertFalse(answers.any { "secret" in it || "비밀" in it })
        assertEquals(emptyList<String>(), fake.calls.toList())
        assertEquals(0, jdbcClient.sql("select count(*) from submission_key where project_id = ?").param(foreign.id.value).query(Int::class.java).single())
    }

    @Test
    @DisplayName("작업은 단계로 거르고, PR은 따로 모아 본다")
    fun listsTasksAndPullRequests() {
        val project: Project = projects.create(viewer)
        projects.insertTask(project, "QUEUED", issue = 1)
        pullRequest(projects.insertTask(project, "PR_OPENED", issue = 2), 7, "OPEN")
        pullRequest(projects.insertTask(project, "PR_OPENED", issue = 3), 8, "MERGED")
        val base = "/ui/projects/${project.id.value}"

        val tasks: Page = client.get("$base/tasks")
        assertEquals("전체 3 대기 중 1 실행 중 0 답변 필요 0 검토 중 1 실패 0 종료 1", tasks.line("전체 3"))
        assertTrue(client.get(tasks.href("stage-waiting")).text.let { "#1" in it && "#2" !in it })
        assertTrue("여기에 해당하는 작업이 없습니다." in client.get(tasks.href("stage-failed")).text)
        val pulls: Page = client.get("$base/pulls")
        assertTrue(pulls.text.indexOf("PR #7") in 0..<pulls.text.indexOf("PR #8"), pulls.text)
        assertTrue("아직 연 PR이 없습니다." in client.get("/ui/projects/${projects.create(viewer).id.value}/pulls").text)
        assertEquals(400, client.get("$base/tasks?stage=none").response.statusCode())
        // 돌아온 사이에 줄어 없는 쪽이면 첫 쪽이다.
        assertTrue("#2" in client.get("$base/tasks?stage=REVIEW&page=2").text && "PR #7" in client.get("$base/pulls?page=2").text)
    }

    @Test
    @DisplayName("작업 상세에서 저장소는 프로젝트의 개요로, 돌아가기는 떠난 화면의 그 줄로 간다. 어디서 왔는지 모르면 프로젝트의 작업 목록이다")
    fun returnsFromTask() {
        val project: Project = projects.create(viewer)
        val task: String = projects.insertTask(project, "PR_OPENED", issue = 2)
        pullRequest(task, 7, "OPEN")
        val base = "/ui/projects/${project.id.value}"

        val direct: Page = client.get("/ui/tasks/$task")
        assertEquals("$base $base/tasks#$task", "${direct.href("repo")} ${direct.href("back")}")
        mapOf("/ui/projects" to "프로젝트 목록으로", "/ui/inbox" to "할 일로", "/ui/tasks" to "작업 목록으로", base to "프로젝트 개요로", "$base/tasks?stage=REVIEW" to "검토 중 목록으로", "$base/pulls" to "PR 목록으로", "$base/issues/2" to "이슈로").forEach { (list, label) ->
            // 목록에 그 줄의 id가 있어야 돌아왔을 때 보인다.
            assertEquals("/ui/tasks/$task", client.get(list).href(task), list)
            val opened: String = client.send(HttpRequest.newBuilder(URI("http://127.0.0.1:$port/ui/tasks/$task")).header("Referer", "http://127.0.0.1:$port$list")).location()
            val page: Page = client.get(opened)
            assertEquals("$list#$task", page.href("back"))
            assertTrue(page.line("←").startsWith("← $label "), page.line("←"))
        }
    }

    @Test
    @DisplayName("PR을 어디까지 맡을지 하나로 고른다. 처음에는 리뷰하지 않는다. 규칙은 따로 고치고, 거절되면 적은 값을 두고 이유를 보여 준다")
    fun choosesReviewMode() {
        val project: Project = projects.create(viewer)
        val url = "/ui/projects/${project.id.value}/auto-merge"
        fake.taskAgents = emptyList()
        val empty: Page = client.get(url)
        assertTrue("PR을 리뷰하지 않습니다. 모든 PR을 직접 검토하고 병합합니다." in empty.text && "정해야 PR을 리뷰할 수 있습니다." in empty.text, empty.text)
        registerAgent.execute(testAgent())
        fake.taskAgents = listOf("kotlin-backend", "other")

        val page: Page = client.get(url)
        assertEquals(listOf("OFF", "REVIEW", "MERGE") to "OFF", PageForm(page, "mode-save").let { it.choices("mode") to it.fields["mode"] })
        assertEquals(url, click(page, "mode-save", "mode" to "REVIEW").location())
        val judging: Page = client.get(url)
        assertTrue("리뷰하지 않음" in page.lines && "판정만" in judging.lines, judging.text)
        assertTrue("ADE가 생성한 PR과 외부 PR을 merge-reviewer 에이전트가 리뷰하고, 판정 결과와 이유를 PR에 댓글로 남깁니다. 병합은 직접 진행해야 합니다." in judging.text, judging.text)
        assertEquals(url, click(judging, "mode-save", "mode" to "MERGE").location())
        val on: Page = client.get(url)
        assertEquals("MERGE", PageForm(on, "mode-save").fields["mode"])
        assertTrue("판정 결과와 이유를 PR에 댓글로 남깁니다. 문서만 변경한 T1 PR은 자동 병합하고, 나머지는 승인을 요청합니다. 외부 PR에서 결정이 필요한 사항은 최종 결정권자(${viewer.login})에게 PR에서 확인을 요청합니다." in on.text && "파일 10개나 300줄" in on.text, on.text)

        val form = PageForm(on, "save")
        // 코드를 쓰는 에이전트는 고를 수 없다. 읽기만 하는 에이전트는 고를 수 있다.
        assertEquals(listOf("", "other", "reader", "merge-reviewer"), form.choices("reviewer"))
        assertTrue("*payment*" in form.fields.getValue("protectedPaths"))
        val rejected: Page = click(on, "save", "protectedPaths" to "<b>a</b>", "maxLines" to "많이")
        assertEquals(422, rejected.response.statusCode())
        assertTrue("숫자로 적습니다" in rejected.text, rejected.text)
        assertFalse("<b>" in rejected.html)
        assertEquals("<b>a</b> 많이", PageForm(rejected, "save").fields.let { "${it["protectedPaths"]} ${it["maxLines"]}" })
        assertEquals(url, click(rejected, "save", "maxLines" to "20", "protectedPaths" to "docs\r\n\r\n *.sql ").location())
        val saved: Page = client.get(url)
        // 저장한 규칙에 없는 기본값을 알리고, 누르면 더한다. 적어 둔 것과 다른 규칙은 그대로다.
        assertTrue("규칙에 없는 보호 경로" in saved.text && "Makefile, *.sh" in saved.text && "migrations, *auth*" in saved.text && "id=\"missing-paths\"" !in on.html, saved.text)
        assertEquals("MERGE docs\n*.sql 20", "${PageForm(saved, "mode-save").fields["mode"]} " + PageForm(saved, "save").fields.let { "${it["protectedPaths"]} ${it["maxLines"]}" })

        assertEquals(url, click(saved, "add-paths").location())
        val added: Page = client.get(url)
        assertTrue("id=\"missing-paths\"" !in added.html && PageForm(added, "save").fields.let { it.getValue("protectedPaths").startsWith("docs\n*.sql\nmigration\n") && it["maxLines"] == "20" }, added.html)
        assertEquals("MERGE", PageForm(added, "mode-save").fields["mode"])
        assertEquals(409, click(saved, "add-paths").response.statusCode())
        jdbcClient.sql("update project_auto_merge set version = version - 1, protected_paths = 'docs\\n*.sql'").update()

        // 병합할 PR은 지금의 값이 채워져 있고, 다른 것을 고치거나 판정만 했다가 다시 맡겨도 그대로다.
        fun target(page: Page): String? = PageForm(page, "save").fields["goalOnly"]
        assertEquals("false", target(saved))
        assertEquals(url, click(saved, "save", "goalOnly" to "true").location())
        val goalOnly: Page = client.get(url)
        assertTrue("목표로 생성한 PR이 아니면 판정만 합니다. 목표로 생성한 PR 중 문서만 변경한 T1 PR은 자동 병합하고, 나머지는 승인을 요청합니다." in goalOnly.text && "최종 결정권자(" !in goalOnly.text, goalOnly.text)
        assertEquals("true", target(goalOnly))
        assertEquals(url, click(goalOnly, "save", "maxFiles" to "9").location())
        assertEquals("true true", target(click(client.get(url), "save", "maxFiles" to "많이")) + " " + target(client.get(url)))
        listOf("REVIEW", "MERGE").forEach { assertEquals(url, click(client.get(url), "mode-save", "mode" to it).location()) }
        val again: Page = client.get(url)
        assertEquals("true", target(again))
        assertEquals(url, click(again, "save", "goalOnly" to "false").location())
        assertTrue("목표로 생성한 PR이 아니면" !in client.get(url).text)

        // 자동 병합 범위는 "문서만"에서 시작한다. 고르면 바뀌고, 다른 것을 고치거나 판정만 했다가 다시 맡겨도 그대로다. 없는 값이면 거절하고 적은 것을 둔다.
        fun scope(page: Page): String? = PageForm(page, "save").fields["scope"]
        assertEquals(listOf("DOCUMENTS", "SMALL_CHANGES") to "DOCUMENTS", PageForm(client.get(url), "save").choices("scope") to scope(client.get(url)))
        assertEquals(url, click(client.get(url), "save", "scope" to "SMALL_CHANGES").location())
        assertTrue("규칙을 충족한 T1, T2 PR은 자동 병합하고, 나머지는" in client.get(url).text, client.get(url).text)
        assertEquals(url, click(client.get(url), "save", "maxFiles" to "8").location())
        listOf("REVIEW", "MERGE").forEach { assertEquals(url, click(client.get(url), "mode-save", "mode" to it).location()) }
        assertEquals("SMALL_CHANGES SMALL_CHANGES", scope(client.get(url)) + " " + scope(click(client.get(url), "save", "maxFiles" to "많이")))
        assertTrue("자동 병합 범위를 고릅니다." in click(client.get(url), "save", "scope" to "ALL").text)
        assertEquals(url, click(client.get(url), "save", "scope" to "DOCUMENTS").location())

        // 넘긴 이유와 스스로 병합한 것을 작업과 PR의 목록에서 본다.
        val held: String = projects.insertTask(project, "PR_OPENED", issue = 2).also { pullRequest(it, 7, "OPEN") }
        val merged: String = projects.insertTask(project, "PR_OPENED", issue = 3).also { pullRequest(it, 8, "MERGED") }
        fun insert(task: String, status: String) = jdbcClient.sql("insert into auto_merge (task_id, status, head_commit, head_since, reason, policy_version, updated_at) values (?, ?, 'c', now(6), '보호 경로의 파일을 변경했습니다: `<i>.sql`', 1, now(6))").params(task, status).update()
        insert(held, "HELD")
        insert(merged, "MERGED")
        val pulls: Page = client.get("/ui/projects/${project.id.value}/pulls")
        assertTrue("직접 확인해 주세요: 보호 경로의 파일을 변경했습니다: <i>.sql" in pulls.text && "ADE가 자동 병합했습니다." in pulls.text, pulls.text)
        assertFalse("<i>" in pulls.html)
        assertTrue("직접 확인해 주세요" in client.get("/ui/tasks/$held").text)
        // 모든 PR이 이미 규칙을 따르면 미리 보여 줄 것이 없다.
        assertFalse("id=\"preview\"" in client.get(url).html)

        // 멈춘 이유와 모은 것을 자동 병합 화면에서 본다.
        jdbcClient.sql("update auto_merge set after_status = 'FAILED', revert_url = 'https://github.com/octo/sample/pull/9' where task_id = ?").param(merged).update()
        jdbcClient.sql("update project_auto_merge set mode = 'REVIEW', halted_reason = 'PR #8 병합 뒤 기준 브랜치의 CI가 실패했습니다.' where project_id = ?").param(project.id.value).update()
        val results: Page = client.get(url)
        assertTrue(Regex("id=\"state\" class=\"badge tone-critical\">병합 멈춤<").containsMatchIn(results.html), results.html)
        listOf("자동 병합을 멈췄습니다. PR #8 병합 뒤", "자동 병합 여부를 확인한 ADE의 PR 중 1개가 병합됐고, 그중 1개(100%)는 ADE가 자동 병합했습니다. 병합한 뒤의 CI는 통과 0개, 실패 1개, 알 수 없음 0개입니다.", "직접 검토할 PR", "보호 경로의 파일을 변경했습니다: <i>.sql", "병합한 뒤 CI가 실패했습니다.")
            .forEach { assertTrue(it in results.text, "$it: ${results.text}") }
        assertEquals("https://github.com/octo/sample/pull/9", results.href("$merged-revert"))
        assertFalse("<i>" in results.html)
        assertTrue("ADE가 자동 병합했거나, 최종 결정권자의 승인을 받아 병합한 PR입니다." in results.text && "자동 리뷰 기록이 없습니다." in results.text, results.text)
        jdbcClient.sql(
            "insert into task_fix (task_id, fix_number, kind, head_commit, reviewer, created_at, result, finished_at, report) values (?, 1, 'MERGE_REVIEW', 'c', 'merge-reviewer', now(6), 'APPROVED', now(6), '**이름**만 바꿨다.\n<b>끝</b>')",
        ).param(merged).update()
        // 밖에서 연 PR은 ADE의 PR과 섞지 않고 따로 센다.
        jdbcClient.sql("update task set kind = 'REVIEW' where id = ?").param(merged).update()
        assertTrue("자동 병합 여부를 확인한 ADE의 PR" !in client.get(url).text && "외부 PR은 ADE가 1개를 병합했습니다." in client.get(url).text, client.get(url).text)
        jdbcClient.sql("update task set kind = 'CHANGE' where id = ?").param(merged).update()
        val reviewed: Page = client.get(url)
        assertTrue("<strong>이름</strong>만 바꿨다." in reviewed.html && "<b>끝</b>" in reviewed.text && "id=\"$merged-review\"" in reviewed.html, reviewed.html)
        assertFalse("<b>" in reviewed.html || "자동 리뷰 기록이 없습니다." in reviewed.text)

        // 그대로 두면 판정만 하고, 멈춘 이유는 할 일에서 사라진다.
        assertEquals(url, click(client.get(url), "keep-halted").location())
        assertFalse("자동 병합을 멈췄습니다." in client.get(url).text || "id=\"keep-halted\"" in client.get(url).html)
        assertEquals("REVIEW", PageForm(client.get(url), "mode-save").fields["mode"])
        assertEquals(url, click(client.get(url), "mode-save", "mode" to "OFF").location())
        val off: Page = client.get(url)
        // 병합까지 맡기면 따를 열린 PR만 보여 준다. 이 서버는 worker를 꺼 두어 GitHub를 읽지 않는다. 그래도 맡길 수 있다.
        assertTrue("'판정하고 병합'으로 바꾸면 ADE가 main에 연 PR 1개가 바로 이 규칙을 따릅니다(확인 전 1)." in off.text && "worker를 꺼 두어 GitHub를 읽지 않습니다." in off.text, off.text)
        assertTrue("$held-preview-pr" in off.html && "$merged-preview-pr" !in off.html && "id=\"mode-save\"" in off.html)
        assertFalse("직접 확인해 주세요" in client.get("/ui/tasks/$held").text)
        assertTrue("ADE가 자동 병합했습니다." in client.get("/ui/tasks/$merged").text)
    }

    @Test
    @DisplayName("리뷰 설정 화면을 열어 둔 사이에 서버가 자동 병합을 멈추거나 다른 사람이 리뷰를 끄면, 그 화면에서 저장해도 다시 켜지 않는다")
    fun keepsModeFromStaleForm() {
        registerAgent.execute(testAgent())
        val project: Project = projects.create(viewer)
        val url = "/ui/projects/${project.id.value}/auto-merge"
        fun mode(): String = jdbcClient.sql("select concat(mode, ' ', ifnull(halted_reason, '-')) from project_auto_merge where project_id = ?").param(project.id.value).query(String::class.java).single()
        click(client.get(url), "mode-save", "mode" to "MERGE")

        val merging: Page = client.get(url)
        jdbcClient.sql("update project_auto_merge set mode = 'REVIEW', version = version + 1, halted_reason = 'PR #8' where project_id = ?").param(project.id.value).update()
        click(merging, "mode-save", "decisionMaker" to "lead")
        assertEquals("REVIEW PR #8", mode())

        val halted: Page = client.get(url)
        click(client.get(url), "mode-save", "mode" to "OFF")
        click(halted, "keep-halted")
        assertTrue(mode().startsWith("OFF"), mode())
    }

    @Test
    @DisplayName("밖에서 연 PR도 같은 설정으로 맡는다. 그 PR의 작업은 누구 차례인지와 판정을 말하고, 이슈나 ADE의 검증은 말하지 않는다")
    fun reviewsOutsidePullRequests() {
        val project: Project = projects.create(viewer)
        val url = "/ui/projects/${project.id.value}/auto-merge"
        registerAgent.execute(testAgent())
        fake.taskAgents = listOf("kotlin-backend")
        assertEquals(url, click(client.get(url), "mode-save", "mode" to "REVIEW").location())

        val task: String = projects.insertTask(project, "PR_OPENED", issue = 12).also { pullRequest(it, 12, "OPEN") }
        jdbcClient.sql("update task set kind = 'REVIEW', agent_name = null where id = ?").param(task).update()
        fun judge(status: String, reason: String) = jdbcClient.sql("replace into auto_merge (task_id, status, head_commit, head_since, reason, policy_version, updated_at) values (?, ?, 'c', utc_timestamp(6), ?, 0, utc_timestamp(6))").params(task, status, reason).update()
        fun show(): Page = client.get("/ui/tasks/$task")
        judge("RETURNED", "수정이 필요하다고 판정했습니다.")
        assertTrue("PR을 올린 쪽을 기다립니다" in show().text && "수정이 필요하다고 판정했습니다." in show().text, show().text)
        judge("WAITING", "CI가 끝나기를 기다립니다.")
        assertTrue("PR을 리뷰할 때를 기다립니다" in show().text, show().text)
        judge("HELD", "담당자의 확인이 필요하다고 판정했습니다.")
        val held: Page = show()
        assertTrue("내 차례" in held.text && "이 PR을 어떻게 할지 정해 주세요" in held.text && "외부 PR" in held.text && "없음. 이 PR을 리뷰만 합니다." in held.text, held.text)
        assertFalse("id=\"issue\"" in held.html || "ADE의 검증" in held.text || "에이전트의 보고" in held.text, held.text)
        jdbcClient.sql("insert into task_fix (task_id, fix_number, head_commit, kind, reviewer, base_branch, created_at, result, finished_at, report) values (?, 1, 'c', 'MERGE_REVIEW', 'merge-reviewer', 'old', utc_timestamp(6), 'APPROVED', utc_timestamp(6), '좋다')").param(task).update()
        assertTrue("지난 기준 브랜치" in show().text && "기준 브랜치가 바뀌기 전에 old와 비교한 리뷰입니다." in show().text, show().text)
        assertTrue("리뷰만" in client.get("/ui/tasks").text && "기본 에이전트" !in client.get("/ui/tasks").text, client.get("/ui/tasks").text)
        val pulls: Page = client.get("/ui/projects/${project.id.value}/pulls")
        assertTrue("담당자의 확인이 필요하다고 판정했습니다." in pulls.text, pulls.text)
        assertTrue("#12 외부 PR 담당자의 확인이 필요하다고 판정했습니다." in client.get("/ui/inbox").text, client.get("/ui/inbox").text)
        assertTrue("외부 PR" in client.get(url).text && "$task-pr" in client.get(url).html, client.get(url).text)

        // 병합까지 맡기면 누구에게 묻는지 말하고, 고른 사람을 채워 둔다. GitHub의 이름이 아니면 까닭을 보인다.
        assertTrue("비워 두면 ${viewer.login} 입니다." in client.get(url).text, client.get(url).text)
        assertEquals(url, click(client.get(url), "mode-save", "mode" to "MERGE", "decisionMaker" to "@lead-dev").location())
        val merging: Page = client.get(url)
        assertTrue("외부 PR에서 결정이 필요한 사항은 최종 결정권자(lead-dev)에게 PR에서 확인을 요청합니다." in merging.text, merging.text)
        assertEquals("MERGE lead-dev", PageForm(merging, "mode-save").fields.let { "${it["mode"]} ${it["decisionMaker"]}" })
        assertTrue("id=\"missing-paths\"" !in client.get(url).html && "Makefile" in PageForm(client.get(url), "save").fields.getValue("protectedPaths"), client.get(url).text)
        assertTrue("최종 결정권자에는 GitHub 이름 하나를 적습니다." in click(client.get(url), "mode-save", "decisionMaker" to "a b").text)
        jdbcClient.sql("update task_fix set base_branch = 'main' where task_id = ?").param(task).update()
        jdbcClient.sql("insert into inquiry (subject_kind, subject_id, repo, project_id, issue_number, question, options, status, asked_at, decider) values ('TASK', ?, ?, ?, 12, '#12의 현재 코드를 병합할까요?', '[\"지금 코드를 병합한다\", \"병합하지 않는다\"]', 'OPEN', utc_timestamp(6), 'lead-dev')")
            .params(task, project.repository.name, project.id.value).update()
        assertTrue("질문에 답해 주세요" in show().text && "지금 코드를 병합한다" in show().text, show().text)
        // 기준 branch만 합친 commit이면 앞의 리뷰를 그대로 쓴다.
        jdbcClient.sql("update inquiry set status = 'ANSWERED', answer = '지금 코드를 병합한다', answered_option = 1, answered_by = 'lead-dev', closed_at = utc_timestamp(6)").update()
        jdbcClient.sql("update pull_request set head_commit = 'd', state = 'MERGED', ended_at = utc_timestamp(6) where task_id = ?").param(task).update()
        jdbcClient.sql("update auto_merge set status = 'MERGED', head_commit = 'd', earlier_heads = 'c', inquiry_id = (select max(id) from inquiry) where task_id = ?").param(task).update()
        val merged: String = show().text
        assertTrue("에 병합한다고 답해 ADE가 병합했습니다." in merged && "lead-dev가 Q" in merged && "그 뒤에 기준 브랜치를 병합한 커밋은 GitHub CI로만 확인합니다." in merged && "지난 커밋" !in merged, merged)
        jdbcClient.sql("update pull_request set state = 'OPEN', ended_at = null where task_id = ?").param(task).update()
        judge("HELD", "담당자의 확인이 필요하다고 판정했습니다.")

        // 맡지 않기로 하면 할 일이 아니다.
        assertEquals(url, click(client.get(url), "mode-save", "mode" to "OFF").location())
        assertTrue("이 프로젝트에서는 PR을 리뷰하지 않습니다" in show().text, show().text)
        assertFalse("$task-pr" in client.get(url).html)
    }

    @Test
    @DisplayName("프로젝트가 일을 맡지 않거나 자동 병합이 사람을 기다리면 작업의 화면이 그렇게 말한다. 거절될 버튼은 보이지 않는다")
    fun explainsHeldTasks() {
        val project: Project = projects.create(viewer)
        val failed: String = projects.insertTask(project, "FAILED", issue = 1)
        val opened: String = projects.insertTask(project, "PR_OPENED", issue = 2).also { pullRequest(it, 7, "OPEN") }
        fun show(task: String): Page = client.get("/ui/tasks/$task")
        jdbcClient.sql("insert into auto_merge (task_id, status, head_commit, head_since, reason, policy_version, updated_at) values (?, 'WAITING', 'c', utc_timestamp(6), ?, 1, utc_timestamp(6))").params(opened, AutoMergeState.BASE_FAILED).update()

        jdbcClient.sql(
            "insert into project_auto_merge (project_id, mode, reviewer, merge_method, max_files, max_lines, protected_paths, version, updated_at) values (?, 'MERGE', 'merge-reviewer', 'MERGE', 10, 300, '', 1, utc_timestamp(6))",
        ).param(project.id.value).update()

        assertTrue("기준 브랜치의 CI 문제를 해결해 주세요" in show(opened).text && "id=\"review\"" in show(opened).html, show(opened).text)
        jdbcClient.sql("update auto_merge set reason = '앞의 PR을 기다립니다.'").update()
        assertTrue("ADE가 확인하고 있는 PR입니다" in show(opened).text)
        jdbcClient.sql("update auto_merge set updated_at = utc_timestamp(6) - interval 2 hour").update()
        jdbcClient.sql("update task set updated_at = utc_timestamp(6) - interval 2 hour where id = ?").param(opened).update()
        assertTrue("한 시간 넘게 GitHub에서 이 PR을 읽지 못했습니다." in show(opened).text, show(opened).text)

        jdbcClient.sql("update project set state = 'PAUSED' where id = ?").param(project.id.value).update()
        assertTrue("프로젝트를 멈춰 두어 '다시 시도'를 눌러도 다시 시작할 때까지 기다립니다." in show(failed).text && "id=\"retry\"" in show(failed).html, show(failed).text)
        assertTrue("프로젝트가 멈춰 PR을 읽지 않고 있습니다" in show(opened).text && "PR을 직접 확인해 주세요" in show(opened).text && "ADE가 확인하고 있는 PR입니다" !in show(opened).text, show(opened).text)
        jdbcClient.sql("update project set state = 'BLOCKED', blocked_reason = '설치를 지웠습니다.' where id = ?").param(project.id.value).update()
        assertTrue("지금은 다시 맡길 수 없습니다." in show(failed).text && "id=\"retry\"" !in show(failed).html && "id=\"dismiss\"" in show(failed).html, show(failed).text)

        val pushed: String = projects.insertTask(project, "PUSHED", issue = 3)
        assertTrue("PR을 열지 못하고 있습니다" in show(pushed).text && "할 일이 없습니다" !in show(pushed).text, show(pushed).text)

        // 병합한 뒤의 실패는 되돌리는 PR로 이어진다. GitHub에서 다시 읽기 전이라 PR이 아직 열려 있어도 병합한 것이다.
        jdbcClient.sql("update project set state = 'READY', blocked_reason = null where id = ?").param(project.id.value).update()
        jdbcClient.sql("update auto_merge set status = 'MERGED', reason = null, after_status = 'WATCHING'").update()
        assertTrue("PR이 병합되어 끝났습니다" in show(opened).text && "검토 중" !in show(opened).text, show(opened).text)
        jdbcClient.sql("update auto_merge set after_status = 'FAILED', revert_url = 'https://github.com/${project.repository.name}/pull/9'").update()
        // 서버가 병합한 것의 CI는 두 곳에 함께 적는다(MergeWatcher).
        jdbcClient.sql("update pull_request set merge_commit = 'm', after_status = 'FAILED', after_since = utc_timestamp(6), after_next_check_at = utc_timestamp(6) where task_id = ?").param(opened).update()
        assertEquals("https://github.com/${project.repository.name}/pull/9", show(opened).href("review"))
        jdbcClient.sql("update auto_merge set revert_url = null, revert_failure = '충돌해 되돌리지 못했습니다.'").update()
        assertTrue("롤백 PR은 생성하지 않았습니다. 충돌해 되돌리지 못했습니다." in show(opened).text, show(opened).text)
    }

    @Test
    @DisplayName("이슈와 거기에 맡긴 일을 함께 보여 준다. GitHub에 닿지 않아도 화면은 열린다")
    fun listsIssues() {
        val project: Project = projects.create(viewer)
        val base = "/ui/projects/${project.id.value}/issues"
        assertTrue("열린 이슈가 없습니다." in client.get(base).text)
        fake.issues.issues[project.repository.name] = listOf(testIssue(1, "<script>alert(1)</script>"), testIssue(2, association = "NONE"), testIssue(3, isGoal = true)) + (4..31).map { testIssue(it) }
        projects.insertTask(project, "FAILED", issue = 1)

        val page: Page = client.get(base)
        assertTrue("<script>alert(1)</script> 작업 실패" in page.line("#1 "), page.line("#1 "))
        assertFalse("<script>alert" in page.html)
        assertTrue("권한이 없는 사람이 쓴 이슈" in page.line("#2 "))
        assertTrue("나눈 이슈에 맡깁니다." in page.line("#3 "))
        assertEquals("$base?page=2", page.href("next"))
        assertTrue("#31 " in client.get("$base?page=2").text)
        assertTrue("맡을 수 있는 에이전트가 없습니다." in page.text)
        assertFalse("id=\"submit-" in page.html)

        mapOf(GitHubUnavailableException("속사정") to "GitHub에 닿지 않거나", IllegalStateException("속사정") to "이슈를 읽을 수 없습니다").forEach { (failure, message) ->
            fake.issues.failure = failure
            listOf(base, "$base/1").map { client.get(it) }.forEach {
                assertEquals(200, it.response.statusCode())
                assertTrue(message in it.text, it.text)
                assertFalse("속사정" in it.html)
            }
        }
    }

    @Test
    @DisplayName("이슈의 목록에서 이슈를 등록하고 그 이슈의 화면으로 간다. 같은 화면에서 두 번 보내도 하나고, 비밀 값은 가린다")
    fun registersIssue() {
        val project: Project = projects.create(viewer)
        val base = "/ui/projects/${project.id.value}/issues"
        val page: Page = client.get(base)
        assertFalse("<details id=\"register\" open" in page.html || "공개 저장소라" in page.text || "id=\"unfiled\"" in page.html)

        val sent: Array<Pair<String, String>> = arrayOf("title" to " 주문이 <b>두 번</b> 접수된다 ", "body" to "첫 줄\r\npassword=hunter2 뒤")
        repeat(2) { assertEquals("$base/501", click(page, "register-send", *sent).location()) }
        val body: String = fake.createdIssues.created.values.single()
        assertTrue("\n첫 줄\npassword=*** 뒤\n" in body && "ADE 화면에서 등록한 이슈입니다(`${viewer.login}`)." in body, body)
        assertTrue("주문이 <b>두 번</b> 접수된다" in client.get("$base/501").text)
        assertEquals("FILED SCREEN 0 ${viewer.userId.value}", jdbcClient.sql("select concat_ws(' ', status, origin, depth, created_by) from filed_issue").query(String::class.java).single())

        // 같은 화면에서 내용을 바꿔 보내면 적은 것을 다시 보여 주고, 한 번 더 누르면 등록한다.
        val changed: Page = click(page, "register-send", "title" to "둘", "body" to "다른 글")
        assertEquals(409, changed.response.statusCode())
        assertTrue("이미 다른 내용으로 등록했습니다." in changed.text, changed.text)
        assertEquals("$base/502", click(changed, "register-send").location())

        jdbcClient.sql("update github_repository set is_private = false where id = ?").param(project.repository.id).update()
        assertTrue("공개 저장소라 누구나 볼 수 있습니다." in client.get(base).text)
    }

    @Test
    @DisplayName("등록하지 못하면 이유와 함께 적은 것을 그대로 보여 준다. GitHub에 닿지 않으면 목록에서 기다리는 것을 보여 준다")
    fun explainsUnregistered() {
        val project: Project = projects.create(viewer)
        val base = "/ui/projects/${project.id.value}/issues"
        fake.issues.issues[project.repository.name] = listOf(testIssue(7, "로그인이 안 된다."))
        val page: Page = client.get(base)

        val duplicate: Page = click(page, "register-send", "title" to "로그인이 안 된다", "body" to "<i>본문</i>")
        assertEquals(409, duplicate.response.statusCode())
        assertTrue("제목이 같은 열린 이슈가 있어 등록하지 않았습니다." in duplicate.text, duplicate.text)
        assertEquals("$base/7", duplicate.href("error-link"))
        assertEquals("로그인이 안 된다|<i>본문</i>", PageForm(duplicate, "register-send").fields.let { "${it["title"]}|${it["body"]}" })
        assertFalse("<i>" in duplicate.html)

        fake.createdIssues.failure = IssueRefusedException("저장소가 이슈를 쓰지 않습니다.")
        val refused: Page = click(duplicate, "register-send", "title" to "회원 가입이 안 된다")
        assertEquals(409, refused.response.statusCode())
        assertTrue("저장소가 이슈를 쓰지 않습니다." in refused.text && "id=\"unfiled\"" !in refused.html, refused.text)
        assertTrue("등록 실패" in client.get(base).text)

        // 고친 뒤 다시 등록했으면 거절된 것은 보여 주지 않는다.
        fake.createdIssues.failure = GitHubUnavailableException("속사정")
        assertEquals(base, click(refused, "register-send").location())
        val waiting: Page = client.get(base)
        assertTrue("회원 가입이 안 된다" in waiting.text && "등록 대기" in waiting.text && "ADE가 이어서 등록합니다." in waiting.text && "등록 실패" !in waiting.text, waiting.text)
        assertFalse("속사정" in waiting.html || "<i>" in waiting.html)

        // 기다리던 사이에 같은 이슈가 생겼으면 그 이슈를 알려 준다.
        jdbcClient.sql("update filed_issue set status = 'DUPLICATE', duplicate_of = 7, reason = '그사이 제목이 같은 이슈가 생겨 등록하지 않았습니다.', settled_at = created_at + interval 1 second where status = 'PENDING'").update()
        val late: Page = client.get(base)
        assertTrue("회원 가입이 안 된다" in late.text && "그사이 제목이 같은 이슈가 생겨" in late.text && "#7 보기" in late.text, late.text)

        listOf("title" to " ", "body" to "", "title" to "가".repeat(201), "body" to "<!-- 숨김 -->", "key" to "").forEach { change ->
            val rejected: Page = click(client.get(base), "register-send", *arrayOf("title" to "제목", "body" to "본문").filter { it.first != change.first }.toTypedArray(), change)
            assertEquals(400, rejected.response.statusCode(), change.toString())
            assertTrue("role=\"alert\"" in rejected.html, change.toString())
        }
        assertEquals(3, jdbcClient.sql("select count(*) from filed_issue").query(Int::class.java).single())
    }

    @Test
    @DisplayName("일을 맡지 않는 프로젝트와 다른 사람의 프로젝트에는 등록하지 않는다")
    fun rejectsRegistration() {
        val project: Project = projects.create(viewer)
        val base = "/ui/projects/${project.id.value}/issues"
        val page: Page = client.get(base)
        jdbcClient.sql("update project set state = 'PAUSED' where id = ?").param(project.id.value).update()
        assertFalse("id=\"register\"" in client.get(base).html)
        val paused: Page = click(page, "register-send", "title" to "제목", "body" to "본문")
        assertEquals(409, paused.response.statusCode())
        assertEquals("제목", PageForm(paused, "register-send").fields["title"])

        val foreign: Project = projects.create(projects.viewer())
        assertEquals(404, post("/ui/projects/${foreign.id.value}/issues", "key=k&title=a&body=b").response.statusCode())
        assertEquals(0, jdbcClient.sql("select count(*) from filed_issue").query(Int::class.java).single())
    }

    @Test
    @DisplayName("작업의 화면에 발견한 문제와 등록한 이슈를 보여 준다")
    fun showsFindings() {
        val project: Project = projects.create(viewer)
        val task: String = projects.insertTask(project, "FAILED", issue = 7)
        assertFalse("작업 중 발견한 문제" in client.get("/ui/tasks/$task").text)
        listOf("PENDING" to null, "FILED" to 501, "DUPLICATE" to 7, "REFUSED" to null).forEachIndexed { index, (status, number) ->
            jdbcClient.sql(
                """
                insert into filed_issue (id, project_id, origin, depth, title, title_key, body, evidence, task_id, attempt_id, source_number, issue_number, duplicate_of, issue_refusals, status, reason, created_at, settled_at)
                values (?, ?, 'WORK', 1, ?, ?, '본문', '["a.kt:1"]', ?, 'att_1', 7, ?, ?, 0, ?, ?, now(6) + interval ? second, if(? = 'PENDING', null, now(6)))
                """,
            ).params(listOf("fil_$index", project.id.value, "<b>문제</b> $index", "문제$index", task, number.takeIf { status == "FILED" }, number.takeIf { status == "DUPLICATE" }, status, if (status == "REFUSED") "거절했다." else null, index, status)).update()
        }
        val page: Page = client.get("/ui/tasks/$task")
        assertTrue("작업 중 발견한 문제" in page.text && "<b>" !in page.html, page.text)
        assertEquals(listOf("등록 대기", "이슈로 등록함", "이미 있음", "등록 실패"), (0..3).map { index -> listOf("등록 대기", "이슈로 등록함", "이미 있음", "등록 실패").single { it in page.text.substringAfter("<b>문제</b> $index").substringBefore("<b>문제</b>").substringBefore("지시") } })
        assertEquals("https://github.com/${project.repository.name}/issues/501", page.href("fil_1"))
        assertTrue("거절했다." in page.text)
        // 이슈의 목록에는 아직 등록하지 못한 것만 있다.
        val issues: String = client.get("/ui/projects/${project.id.value}/issues").text
        assertTrue("#7 작업 중에 발견했습니다." in issues && "<b>문제</b> 0" in issues && "<b>문제</b> 3" in issues && "<b>문제</b> 1" !in issues, issues)
    }

    @Test
    @DisplayName("이슈의 화면에서 작업과 분석을 맡긴다. 같은 화면에서 두 번 보내면 한 번만 접수한다")
    fun submitsFromIssue() {
        registerAgent.execute(testAgent())
        registerAgent.execute(testAgent(name = "reader", allowedTools = listOf("Read")))
        registerAgent.execute(testAnalyst())
        val project: Project = projects.create(viewer)
        fake.issues.issues[project.repository.name] = listOf(testIssue(1), testIssue(2), testIssue(3, isGoal = true))
        assertTrue("목표의 이슈라 따로 맡길 수 없습니다." in client.get("/ui/projects/${project.id.value}/issues/3").text)
        val prior: String = projects.insertTask(project, "QUEUED", issue = 2)
        val page: Page = client.get("/ui/projects/${project.id.value}/issues/1")
        val form = PageForm(page, "task-submit")
        assertFalse(form.isDisabled)
        assertTrue("검증 (1)" in page.lines && "./gradlew test 저장소 전체" in page.lines, page.text)
        assertEquals("kotlin-backend", form.fields["agent"])
        // 읽기만 하는 에이전트는 고를 수 없다.
        assertEquals(listOf("kotlin-backend"), form.choices("agent"))
        assertFalse("reader" in client.get("/ui/projects/${project.id.value}/settings").html)
        assertEquals(listOf(prior), form.checks("after"))

        val submitted: String = click(page, "task-submit", "instruction" to "첫 줄\r\n둘째 줄", "scope" to "auth").location()
        assertTrue(Regex("/ui/tasks/tsk_[0-9a-f]{32}").matches(submitted), submitted)
        assertEquals(submitted, click(page, "task-submit", "instruction" to "첫 줄\r\n둘째 줄", "scope" to "auth").location())
        assertEquals(1, count("task", project, issue = 1))
        assertEquals("첫 줄\n둘째 줄 auth kotlin-backend", jdbcClient.sql("select concat(instruction, ' ', scope, ' ', agent_name) from task where id = ?").param(submitted.substringAfterLast("/")).query(String::class.java).single())

        // 같은 화면에서 내용을 바꿔 보내면 접수하지 않는다. 새 key를 주어 한 번 더 누르면 맡길 수 있다.
        val changed: Page = click(page, "task-submit", "instruction" to "<b>다른 지시</b>", "scope" to "web")
        assertEquals(409, changed.response.statusCode())
        assertTrue("이 화면에서 이미 다른 내용으로 맡겼습니다." in changed.text)
        assertFalse("<b>" in changed.html)
        val again = PageForm(changed, "task-submit")
        assertEquals("<b>다른 지시</b> web", "${again.fields["instruction"]} ${again.fields["scope"]}")
        assertTrue(click(changed, "task-submit").location().startsWith("/ui/tasks/tsk_"))
        assertEquals(2, count("task", project, issue = 1))

        val analysis: String = click(page, "analysis-submit").location()
        assertEquals(analysis, click(page, "analysis-submit").location())
        assertTrue(analysis.startsWith("/ui/analyses/"), analysis)
        assertEquals(1, count("analysis", project, issue = 1))
    }

    @Test
    @DisplayName("이슈의 목록에서 바로 맡기고 보던 자리로 돌아온다. 이미 작업이 있거나 권한이 없는 사람이 쓴 이슈에는 버튼이 없다")
    fun submitsFromList() {
        registerAgent.execute(testAgent())
        val project: Project = projects.create(viewer)
        val base = "/ui/projects/${project.id.value}/issues"
        fake.issues.issues[project.repository.name] = (1..31).map { testIssue(it, association = if (it == 3) "NONE" else "OWNER") }
        projects.insertTask(project, "FAILED", issue = 2)
        val page: Page = client.get(base)
        assertEquals(listOf(true, false, false), listOf(1, 2, 3).map { "id=\"submit-$it\"" in page.html })

        // 두 번 눌러도 한 번만 접수한다.
        assertEquals(listOf("$base?page=1#issue-1", "$base?page=1#issue-1"), List(2) { click(page, "submit-1").location() })
        assertEquals(1, count("task", project, issue = 1))
        assertEquals("kotlin-backend", jdbcClient.sql("select agent_name from task where issue_number = 1").query(String::class.java).single())
        assertTrue("작업 대기 중" in client.get(base).line("#1 "))
        assertEquals("$base?page=2#issue-31", click(client.get("$base?page=2"), "submit-31").location())

        // 그사이 멈췄으면 이슈의 화면에서 이유를 보여 준다.
        jdbcClient.sql("update project set state = 'PAUSED' where id = ?").param(project.id.value).update()
        val rejected: Page = click(page, "submit-4")
        assertEquals(409, rejected.response.statusCode())
        assertTrue("role=\"alert\"" in rejected.html && "#4 이슈 4" in rejected.text, rejected.text)
        assertTrue("프로젝트를 멈춰 두어 맡길 수 없습니다." in client.get(base).text)
    }

    @Test
    @DisplayName("겹치는 일이 없으면 이슈의 화면은 전과 같다. 있으면 무엇인지와 갈 곳을 버튼 앞에 보여 주고, 보여 준 뒤에 생긴 것이 있으면 한 번 더 보여 준다")
    fun showsOverlaps() {
        registerAgent.execute(testAgent())
        registerAgent.execute(testAnalyst())
        val project: Project = projects.create(viewer)
        val base = "/ui/projects/${project.id.value}/issues"
        fake.issues.issues[project.repository.name] = listOf(testIssue(1), testIssue(2))
        val before: Page = client.get("$base/1")
        assertFalse("task-overlap" in before.html || "acknowledged" in before.html)
        assertTrue("작업 시작" in before.text)

        // 화면을 연 뒤에 PR이 열렸다. 이슈의 화면과 목록 어느 쪽에서 눌러도 접수하지 않는다.
        val list: Page = client.get(base)
        val opened: String = projects.insertTask(project, "PR_OPENED")
        pullRequest(opened, 7, "OPEN")
        val shown: Page = click(before, "task-submit", "instruction" to "하나 더")
        assertEquals(409, shown.response.statusCode())
        assertEquals("https://github.com/${project.repository.name}/pull/7", shown.href("overlap-$opened"))
        assertTrue("PR에 /ade로 시작하는 댓글을 작성해 주세요." in shown.text && "따로 작업 시작" in shown.text, shown.text)
        assertEquals("하나 더", PageForm(shown, "task-submit").fields["instruction"])
        assertEquals(409, click(list, "submit-1").response.statusCode())
        assertFalse("id=\"submit-1\"" in client.get(base).html)
        assertEquals(1, count("task", project, issue = 1))

        // 이슈 전체를 맡은 작업이 진행 중이면 범위를 적어야 한다. 그 전에 본 화면의 것은 PR을 연 뒤에 통하지 않는다.
        assertFalse("범위를 적어야" in shown.text || "required" in shown.html.substringAfter("id=\"task-scope\"").substringBefore(">"))
        jdbcClient.sql("update task set status = 'RUNNING' where id = ?").param(opened).update()
        jdbcClient.sql("delete from pull_request where task_id = ?").param(opened).update()
        val running: Page = client.get("$base/1")
        assertTrue("따로 맡기려면 범위를 적어야 합니다." in running.text && "이슈 전체를 맡아 아직 끝나지 않았습니다." in running.text, running.text)
        assertTrue("required" in running.html.substringAfter("id=\"task-scope\"").substringBefore(">"))
        jdbcClient.sql("update task set status = 'PR_OPENED' where id = ?").param(opened).update()
        pullRequest(opened, 7, "OPEN")
        assertEquals(409, click(running, "task-submit", "scope" to "auth").response.statusCode())

        // 보여 준 뒤에 또 생겼다.
        val merged: String = projects.insertTask(project, "PR_OPENED")
        pullRequest(merged, 8, "MERGED")
        val again: Page = click(shown, "task-submit")
        assertEquals(409, again.response.statusCode())
        assertTrue("PR #8" in again.text && "병합됐습니다." in again.text)
        assertTrue(click(again, "task-submit").location().startsWith("/ui/tasks/tsk_"))
        assertEquals("하나 더", jdbcClient.sql("select instruction from task where status = 'QUEUED'").query(String::class.java).single())

        // 분석만 있는 이슈도 목록에서 바로 맡기지 않는다.
        assertTrue("id=\"submit-2\"" in client.get(base).html)
        val analysis: String = click(client.get("$base/2"), "analysis-submit").location()
        assertFalse("id=\"submit-2\"" in client.get(base).html)
        assertEquals(analysis, client.get("$base/2").href("overlap-${analysis.substringAfterLast("/")}"))
        jdbcClient.sql("update analysis set status = 'SUCCEEDED'").update()
        assertTrue("id=\"submit-2\"" in client.get(base).html)
        jdbcClient.sql("insert into analysis_proposal (analysis_id, proposal_number, scope, instruction, reason, evidence_files) values (?, 1, 'auth', '고친다', '이유', '[]')").param(analysis.substringAfterLast("/")).update()
        assertFalse("id=\"submit-2\"" in client.get(base).html)
        assertTrue("검토하지 않은 제안이 있습니다." in client.get("$base/2").text)

        // 질문만 남긴 것은 보여 주기만 한다. 작업을 맡기면 더 기다리지 않는다.
        jdbcClient.sql("delete from analysis_proposal").update()
        jdbcClient.sql("update analysis set asks_only = true, finished_at = created_at").update()
        assertFalse("id=\"submit-2\"" in client.get(base).html)
        val asked: Page = client.get("$base/2")
        assertTrue("분석하며 물은 것이 있습니다." in asked.text && "답하지 않은 질문이 있습니다." in asked.text && "따로 작업 시작" !in asked.text, asked.text)
        assertTrue(click(asked, "task-submit", "acknowledged" to "").location().startsWith("/ui/tasks/tsk_"))
        assertFalse("답하지 않은 질문이 있습니다." in client.get("$base/2").text)
    }

    @Test
    @DisplayName("먼저 끝날 작업에는 기준 branch가 같은 것만 두고, 언제 시작할 수 있는지와 범위가 달라야 하는지 적는다")
    fun describesPriors() {
        registerAgent.execute(testAgent())
        val project: Project = projects.create(viewer)
        fake.issues.issues[project.repository.name] = listOf(testIssue(1))
        val same: String = projects.insertTask(project, "QUEUED", issue = 1)
        val conflicted: String = projects.insertTask(project, "PR_OPENED", issue = 2)
        pullRequest(conflicted, 7, "OPEN")
        val failing: String = projects.insertTask(project, "PR_OPENED", issue = 3)
        pullRequest(failing, 8, "OPEN")
        val asked: String = projects.insertTask(project, "ASKED", issue = 4)
        val stopped: String = projects.insertTask(project, "FAILED", issue = 5)
        val stuck: String = projects.insertTask(project, "QUEUED", issue = 6)
        val other: String = projects.insertTask(project, "QUEUED", issue = 7)
        // 고치다 실패했지만 PR은 열려 있다.
        val halted: String = projects.insertTask(project, "FAILED", issue = 8)
        pullRequest(halted, 9, "OPEN")
        // 이 이슈의 멈춘 작업을 기다린다. 새 작업이 그 뒤에 시작하면 서로를 기다리게 된다.
        val old: String = projects.insertTask(project, "CANCELED", issue = 1)
        val circular: String = projects.insertTask(project, "QUEUED", issue = 9)
        jdbcClient.sql("insert into task_prior (prior_id, task_id) values (?, ?)").params(old, circular).update()
        jdbcClient.sql("update pull_request set conflicted = true where task_id in (?, ?)").params(conflicted, halted).update()
        jdbcClient.sql("update pull_request set ci_status = 'FAILED' where task_id = ?").param(failing).update()
        jdbcClient.sql("insert into task_prior (prior_id, task_id) values (?, ?)").params(stopped, stuck).update()
        jdbcClient.sql("update task set base_branch = 'release' where id = ?").param(other).update()

        val page: Page = client.get("/ui/projects/${project.id.value}/issues/1")
        assertEquals(listOf(same, conflicted, failing, asked, stuck, halted), PageForm(page, "task-submit").checks("after"))
        fun label(id: String): String = checkNotNull(Regex("<input[^>]*value=\"$id\"[^>]*> <span>([^<]*)<").find(page.html)).groupValues[1]
        assertEquals(
            listOf("#1 이슈 1 (대기 중, 범위가 달라야 함)", "#2 (검토 중, 충돌)", "#3 (검토 중, CI 실패)", "#4 (답변 필요)", "#6 (대기 중, 선행 작업이 멈춤)", "#8 (PR 열림, 충돌)"),
            listOf(same, conflicted, failing, asked, stuck, halted).map { label(it) },
        )
        // 적은 범위에 따라 고를 수 있는지는 browser가 바꾼다(form.js).
        assertEquals(1, Regex("data-scope=\"").findAll(page.html).count())
    }

    @Test
    @DisplayName("선행 작업을 여럿 고르면 모두 기다린다. 거절되면 고른 것이 모두 남는다")
    fun waitsForSeveral() {
        registerAgent.execute(testAgent())
        val project: Project = projects.create(viewer)
        fake.issues.issues[project.repository.name] = listOf(testIssue(1), testIssue(2), testIssue(3))
        val priors: List<String> = listOf(2, 3, 4).map { projects.insertTask(project, "QUEUED", issue = it) }
        val page: Page = client.get("/ui/projects/${project.id.value}/issues/1")
        assertEquals(priors, PageForm(page, "task-submit").checks("after"))
        assertEquals(emptyList<String>(), PageForm(page, "task-submit").valuesOf("after"))

        val rejected: Page = click(page, "task-submit", "scope" to "Auth!", "after" to priors[0], "after" to priors[2])
        assertEquals(400, rejected.response.statusCode())
        assertEquals(listOf(priors[0], priors[2]), PageForm(rejected, "task-submit").valuesOf("after"))

        val submitted: String = click(rejected, "task-submit", "scope" to "").location()
        assertEquals(listOf(priors[0], priors[2]), jdbcClient.sql("select prior.id from task_prior link join task prior on prior.id = link.prior_id where link.task_id = ? order by prior.issue_number").param(submitted.substringAfterLast("/")).query(String::class.java).list())
        assertEquals(listOf(priors[0], priors[2]).map { "/ui/tasks/$it" }, listOf(priors[0], priors[2]).map { client.get(submitted).href("prior-$it") })
    }

    @Test
    @DisplayName("거절되면 적은 값과 key를 두고 이유를 보여 준다")
    fun keepsRejectedWork() {
        registerAgent.execute(testAgent())
        registerAgent.execute(testAgent(name = "reader", allowedTools = listOf("Read")))
        val project: Project = projects.create(viewer)
        jdbcClient.sql("update project set active_revision_id = ? where id = ?").params(projects.addRevision(project, command = null).id.value, project.id.value).update()
        fake.issues.issues[project.repository.name] = listOf(testIssue(1))
        val page: Page = client.get("/ui/projects/${project.id.value}/issues/1")
        assertTrue("정해 둔 검증 명령이 없습니다." in page.text)
        val key: String = PageForm(page, "task-submit").fields.getValue("key")
        listOf(
            arrayOf("scope" to "Auth!") to "400 범위는 영문 소문자",
            arrayOf("instruction" to "가".repeat(4001)) to "400 범위는 영문 소문자",
            arrayOf("agent" to "none") to "422 맡을 에이전트를 고릅니다.",
            arrayOf("agent" to "reader") to "422 이 일을 맡을 수 없는 에이전트입니다. 코드를 고칠 도구가 없거나",
            arrayOf("after" to projects.insertTask(projects.create(projects.viewer()), "QUEUED")) to "422 고른 작업 가운데 뒤에 이을 수 없는 것이 있습니다.",
        ).forEach { (changes, expected) ->
            val rejected: Page = click(page, "task-submit", *changes)
            assertTrue(expected.substringAfter(" ") in rejected.text, "$expected: ${rejected.text}")
            assertEquals(expected.take(3).toInt(), rejected.response.statusCode())
            val kept = PageForm(rejected, "task-submit")
            assertEquals(key, kept.fields["key"])
            // 고를 수 없게 된 값도 말없이 바꾸지 않는다.
            changes.forEach { (name, value) -> assertEquals(value, kept.fields[name]) }
            assertTrue("data-unsent=\"true\"" in rejected.html)
        }
        assertEquals(0, count("task", project, issue = 1))
    }

    @Test
    @DisplayName("맡길 수 없으면 버튼을 잠그고 이유를 보여 준다")
    fun showsObstacle() {
        val ready: Project = projects.create(viewer)
        fun reason(project: Project, issue: Int = 1): String {
            fake.issues.issues[project.repository.name] = listOf(testIssue(1), testIssue(2, association = "NONE"))
            val page: Page = client.get("/ui/projects/${project.id.value}/issues/$issue")
            assertTrue(PageForm(page, "task-submit").isDisabled)
            return page.lines[page.lines.indexOf("에이전트가 코드를 고치고, 검증을 통과하면 PR을 엽니다.") + 1]
        }
        assertEquals("작업을 맡을 수 있는 에이전트가 없습니다. 에이전트 추가", reason(ready))
        registerAgent.execute(testAgent())
        assertTrue(reason(projects.create(viewer, ProjectState.PAUSED)).startsWith("프로젝트를 멈춰 두어"))
        assertTrue(reason(projects.create(viewer, ProjectState.BLOCKED)).startsWith("저장소를 볼 권한이 없어"))
        assertTrue(reason(ready, issue = 2).startsWith("저장소에 권한이 없는 사람이 쓴 이슈라"))
        assertTrue(reason(ready, issue = 3).startsWith("이 번호의 이슈가 없거나"))
    }

    private fun click(page: Page, button: String, vararg changes: Pair<String, String>): Page = client.send(PageForm(page, button).request(port, *changes))

    private fun post(path: String, body: String): Page = client.send(
        HttpRequest.newBuilder(URI("http://127.0.0.1:$port$path")).header("Content-Type", "application/x-www-form-urlencoded").POST(HttpRequest.BodyPublishers.ofString(body)),
    )

    // 옮겨 갈 주소. 서버의 주소는 뗀다.
    private fun Page.location(): String = response.headers().firstValue("Location").orElseThrow { AssertionError("${response.statusCode()} $text") }.removePrefix("http://127.0.0.1:$port")

    private fun installation(id: Long, login: String, status: InstallationStatus = InstallationStatus.ACTIVE) = GitHubInstallation(id, id, login, status, emptyMap())

    private fun candidate(id: Long, name: String, isAdmin: Boolean = true, projectId: ProjectId? = null, isTaken: Boolean = projectId != null) =
        RepositoryCandidate(GitHubRepository(id, 12, name, "main", isPrivate = true), isAdmin, projectId, isTaken)

    private fun verification(revision: ProjectRevision, status: VerificationStatus, reason: String? = null, activateBy: UserId? = null) =
        ProjectVerification(VerificationId("ver_1"), revision.id, status, "a".repeat(40), "sha256:1", reason, Instant.now(), Instant.now(), Instant.now().takeIf { status.isEnded }, activateBy)

    private fun isFolded(page: Page, id: String): Boolean = " open" !in checkNotNull(Regex("<details id=\"$id\"[^>]*>").find(page.html)).value

    // 이슈 자동 처리의 설정. since는 SQL 식이고, 끈 것이면 null이다.
    private fun flow(project: Project, mode: String, since: String?) {
        jdbcClient.sql("insert into project_issue_flow (project_id, mode, since, updated_at) values (?, ?, ${since ?: "null"}, utc_timestamp(6))").params(project.id.value, mode).update()
    }

    // 접수한 분류 하나. createdAt은 SQL 식이다.
    private fun triage(id: String, project: Project, issue: Int, status: String, createdAt: String = "utc_timestamp(6)") {
        jdbcClient.sql("insert into issue_triage (id, project_id, repo, issue_number, author, trusted, status, created_at) values (?, ?, ?, ?, 'owner', true, ?, $createdAt)")
            .params(id, project.id.value, project.repository.name, issue, status).update()
    }

    private fun pullRequest(taskId: String, number: Int, state: String) {
        jdbcClient.sql("update task set pr_url = concat('https://github.com/', repo, '/pull/', :number) where id = :id").param("number", number).param("id", taskId).update()
        jdbcClient.sql("insert into pull_request (task_id, pr_number, state, person_commits, opened_at, ended_at) values (:id, :number, :state, 0, now(6), if(:state = 'OPEN', null, now(6)))").param("id", taskId).param("number", number).param("state", state).update()
    }

    // 정하지 않은 제안이 하나 있는 분석.
    private fun analysis(id: String, project: Project, issue: Int, minutesAgo: Int = 0) {
        jdbcClient.sql("insert into analysis (id, repo, project_id, issue_number, agent_name, status, created_at) values (?, ?, ?, ?, 'analyst', 'SUCCEEDED', now(6) - interval ? minute)")
            .params(id, project.repository.name, project.id.value, issue, minutesAgo).update()
        jdbcClient.sql("insert into analysis_proposal (analysis_id, proposal_number, instruction, reason, evidence_files) values (?, 1, '고친다', '이유', '[]')").param(id).update()
    }

    // 제안 없이 질문만 내고 답을 기다리는 분석.
    private fun asking(id: String, project: Project, issue: Int, minutesAgo: Int) {
        jdbcClient.sql("insert into analysis (id, repo, project_id, issue_number, agent_name, status, asks_only, created_at) values (?, ?, ?, ?, 'analyst', 'SUCCEEDED', true, now(6) - interval ? minute)")
            .params(id, project.repository.name, project.id.value, issue, minutesAgo).update()
        jdbcClient.sql("insert into analysis_question (analysis_id, question_number, question, options, recommended, reason) values (?, 1, '무엇으로', '[\"가\",\"나\"]', 1, '이유')").param(id).update()
    }

    // 접수한 작업과 분석에는 아직 프로젝트의 id가 없을 수 있어 저장소의 이름으로 센다.
    private fun count(table: String, project: Project, issue: Int): Int =
        jdbcClient.sql("select count(*) from $table where repo = ? and issue_number = ?").params(project.repository.name, issue).query(Int::class.java).single()

    companion object {
        private const val MISSING = "prj_00000000000000000000000000000000"
    }
}
