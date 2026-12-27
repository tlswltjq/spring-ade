package com.ade.api

import com.ade.FakeLoginServer
import com.ade.FakeUserGitHub
import com.ade.MySqlTestConfiguration
import com.ade.domain.GitHubInstallation
import com.ade.domain.InstallationStatus
import com.ade.domain.WorkspaceId
import com.ade.storage.InstallationRepository
import java.time.Instant
import java.util.concurrent.Executors
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.system.CapturedOutput
import org.springframework.boot.test.system.OutputCaptureExtension
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.context.annotation.Import
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource

// 로그인이 있는 서버(ade.mode=app)를 HTTPS proxy 뒤에 둔 것처럼 띄운다. 서버는 http로 받고 Host는 밖의 이름이다.
@Tag("db")
@ExtendWith(OutputCaptureExtension::class)
@Import(MySqlTestConfiguration::class, FakeUserGitHub::class)
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = [
        "ade.mode=app", "ade.app.base-url=https://ade.example.com/", "ade.app.slug=my-ade", "ade.app.client-id=${FakeLoginServer.CLIENT_ID}", "ade.app.client-secret=${FakeLoginServer.CLIENT_SECRET}",
        "ade.app.operator-id=${FakeLoginServer.OPERATOR}", "logging.level.org.springframework.security=TRACE",
    ],
)
class LoginTest(
    @param:LocalServerPort private val port: Int,
    @param:Autowired private val jdbcClient: JdbcClient,
    @param:Autowired private val userGitHub: FakeUserGitHub,
    @param:Autowired private val installationRepository: InstallationRepository,
) {
    private val browser = RawBrowser(port, HOST)

    @BeforeEach
    fun clean() {
        listOf("project_audit", "github_installation", "workspace_member", "workspace", "ade_user").forEach { jdbcClient.sql("delete from $it").update() }
        userGitHub.installations.clear()
        userGitHub.usedTokens.clear()
        gitHub.user = FakeLoginServer.OPERATOR to "octocat"
        gitHub.expiresIn = 28_800
        gitHub.refusesRefresh = false
        gitHub.exchanges.clear()
    }

    @Test
    @DisplayName("운영자가 로그인하면 사람과 workspace가 하나 생기고, 열려던 화면으로 돌아간다. 다시 로그인하면 이름만 바뀐다")
    fun logsIn() {
        val asked: RawResponse = browser.get("/ui/tasks?stage=RUNNING")
        assertEquals(302 to "/login", asked.status to asked.location)
        assertTrue("Sign in with GitHub" in browser.get("/login").body)
        val start: String = browser.get("/oauth2/authorization/github").location
        assertTrue(start.startsWith("${gitHub.url}/login/oauth/authorize?") && "redirect_uri=https://ade.example.com/login/oauth2/code/github" in start && "code_challenge=" in start, start)

        val done: RawResponse = browser.logIn()

        assertEquals("/ui/tasks?stage=RUNNING", done.location)
        assertEquals(200, browser.get(done.location).status)
        assertEquals("/ui/projects", browser.get("/").location)
        assertTrue("octocat" in browser.get("/ui/tasks").body && "Sign out" in browser.get("/ui/tasks").body)
        val before: List<String> = rows()
        assertEquals(1, before.size)
        gitHub.user = FakeLoginServer.OPERATOR to "renamed"
        val other = RawBrowser(port, HOST)
        assertEquals("/", other.logIn().location)
        assertEquals(before.map { it.replace("octocat", "renamed") }, rows())
        assertTrue("\"login\":\"renamed\"" in other.get("/api/v1/session").body)
    }

    @Test
    @DisplayName("운영자가 아니면 이름이 같아도 거절하고 아무것도 저장하지 않는다")
    fun refusesOthers() {
        gitHub.user = 777L to "octocat"

        val refused: RawResponse = browser.logIn()

        assertEquals("/login?error=ADE-051", refused.location)
        assertTrue("이 서버의 운영자만 로그인할 수 있습니다" in browser.get(refused.location).body)
        assertEquals(401, browser.get("/api/v1/session").status)
        assertEquals(302, browser.get("/ui/installations/new").status)
        assertEquals("/login", browser.get("/ui/installations/new").location)
        assertEquals(listOf(0, 0, 0, 0), listOf("ade_user", "workspace", "workspace_member", "github_installation").map(::count))
    }

    @Test
    @DisplayName("시작하지 않은 로그인, 다른 browser가 시작한 로그인, 이미 쓴 콜백은 받지 않는다")
    fun refusesForgedLogin() {
        val victim = RawBrowser(port, HOST)
        victim.get("/oauth2/authorization/github")
        val callback: String = browser.callback()
        listOf("/login/oauth2/code/github?code=x&state=forged", callback).forEach { assertEquals("/login?error=ADE-052", victim.get(it).location, it) }
        assertEquals(401, victim.get("/api/v1/session").status)

        assertEquals("/", browser.get(callback).location)
        assertEquals("/login?error=ADE-052", RawBrowser(port, HOST).get(callback).location)
        assertEquals("/login?error=ADE-052", RawBrowser(port, HOST).get("/login/oauth2/code/github?error=access_denied&state=x").location)
    }

    @Test
    @DisplayName("로그인하지 않으면 화면은 로그인으로 보내고 API와 지표는 401이다. CSS와 health만 열려 있다")
    fun asksLogin() {
        listOf("/", "/ui", "/ui/tasks", "/ui/nothing").forEach { assertEquals("/login", browser.get(it).location, it) }
        listOf("/tasks/none", "/agents", "/resources", "/api/v1/session", "/actuator/prometheus", "/actuator", "/nothing", "/login/other").forEach {
            val answer: RawResponse = browser.get(it)
            assertTrue(answer.status == 401 && "application/problem+json" in answer.head && "ADE-050" in answer.body, "$it $answer")
        }
        assertEquals(401, browser.send("POST", "/tasks", """{"repo":"octo/sample","issue":1}""", "Content-Type: application/json").status)
        assertEquals("/login", browser.post("/ui/tasks/none/cancel").location)
        listOf("/ui/style.css", "/ui/form.js", "/ui/refresh.js", "/ui/icon.svg", "/ui/icons.svg", "/ui/land.svg", "/actuator/health").forEach { assertEquals(200, browser.get(it).status, it) }
        // 서명은 받는 쪽이 본다. 여기서는 로그인과 CSRF 때문에 막히지 않는 것만 본다.
        assertFalse(browser.post("/webhooks/github").status in setOf(302, 401, 403))
        assertEquals(401, browser.get("/webhooks/github").status)
    }

    @Test
    @DisplayName("바꾸는 요청은 CSRF token이 있어야 한다. 화면의 form과 JSON 모두 받은 token으로 된다")
    fun checksCsrf() {
        browser.logIn()
        val page: RawResponse = browser.post("/ui/tasks/none/cancel")
        assertTrue(page.status == 403 && "text/html" in page.head && "ADE-053" in page.body, "$page")
        listOf("/tasks/none/cancel", "/webhooks/other").forEach { path ->
            val api: RawResponse = browser.send("POST", path, "")
            assertTrue(api.status == 403 && "application/problem+json" in api.head && "ADE-053" in api.body, "$api")
        }
        assertEquals(403, browser.post("/logout").status)
        assertEquals(403, browser.post("/ui/tasks/none/cancel", mapOf("_csrf" to "forged")).status)
        val others = RawBrowser(port, HOST).also { it.logIn() }.csrf("/ui/tasks")
        assertEquals(403, browser.post("/ui/tasks/none/cancel", others).status)

        // 없는 작업이라 받으면 404다.
        assertEquals(404, browser.post("/ui/tasks/none/cancel", browser.csrf("/ui/tasks")).status)
        val session: String = browser.get("/api/v1/session").body
        fun value(name: String): String = Regex("\"$name\":\"([^\"]+)\"").find(session)!!.groupValues[1]
        assertEquals("octocat" to "X-CSRF-TOKEN", value("login") to value("headerName"))
        assertEquals(404, browser.send("POST", "/tasks/none/cancel", "", "${value("headerName")}: ${value("token")}").status)
        // 화면의 form에도 token이 들어 있다.
        assertTrue("name=\"_csrf\"" in browser.get("/ui/agents/new").body.substringAfter("class=\"fields\""))
    }

    @Test
    @DisplayName("session의 cookie는 Secure, HttpOnly, SameSite=Lax다. 로그인하면 id가 바뀌고 로그아웃하면 못 쓴다")
    fun replacesAndDropsSession() {
        val opened: RawResponse = browser.get("/ui/tasks")
        val cookie: String = opened.headers("Set-Cookie").single()
        listOf("ADE_SESSION=", "Secure", "HttpOnly", "SameSite=Lax", "Path=/").forEach { assertTrue(it in cookie, cookie) }
        val planted: String = browser.cookies.getValue("ADE_SESSION")

        browser.logIn()

        val session: String = browser.cookies.getValue("ADE_SESSION")
        assertNotEquals(planted, session)
        assertEquals(401, RawBrowser(port, HOST).also { it.cookies["ADE_SESSION"] = planted }.get("/api/v1/session").status)
        assertEquals("/login", browser.post("/logout", browser.csrf("/ui/tasks")).location)
        assertEquals(401, RawBrowser(port, HOST).also { it.cookies["ADE_SESSION"] = session }.get("/api/v1/session").status)
        // 주소에 넣은 session의 id는 읽지 않는다.
        assertFalse(RawBrowser(port, HOST).get("/ui/tasks;jsessionid=$session").status == 200)
    }

    @Test
    @DisplayName("ade.app.base-url의 주소로 온 요청만 받고 X-Forwarded-*는 읽지 않는다. 옮겨 갈 곳은 경로로만 알려 준다")
    fun trustsOnlyBaseUrl() {
        listOf("evil.example", "ade.example.com.evil.example", "ade.example.com:8443", "localhost:$port", "127.0.0.1").forEach { host ->
            listOf("/login", "/ui/style.css", "/api/v1/session", "/oauth2/authorization/github").forEach { path ->
                val answer: RawResponse = RawBrowser(port, host).get(path)
                assertTrue(answer.status == 403 && "ADE-053" in answer.body && "frame-ancestors 'none'" in answer.head, "$host $path $answer")
            }
        }
        assertEquals(403, RawBrowser(port, "evil.example").get("/login", "X-Forwarded-Host: $HOST", "Forwarded: host=$HOST").status)
        listOf(HOST, "ADE.example.com", "$HOST:443").forEach { assertEquals(200, RawBrowser(port, it).get("/login").status, it) }
        // 서버가 떴는지는 이 컴퓨터에서 proxy를 거치지 않고도 본다.
        assertEquals(listOf(200, 200, 403), listOf("localhost:8080", "127.0.0.1:$port", "evil.example").map { RawBrowser(port, it).get("/actuator/health").status })

        val forwarded: Array<String> = arrayOf("X-Forwarded-Host: evil.example", "X-Forwarded-Proto: gopher", "X-Forwarded-Prefix: /evil", "X-Forwarded-Port: 1")
        assertEquals("/login", browser.get("/ui/tasks", *forwarded).location)
        assertFalse("evil" in browser.get("/oauth2/authorization/github", *forwarded).location)
    }

    @Test
    @DisplayName("화면에는 local과 같은 header가 붙고, form은 GitHub로도 옮겨 갈 수 있다")
    fun writesSecurityHeaders() {
        listOf("/login", "/ui/tasks", "/resources", "/ui/style.css").forEach { path ->
            val answer: RawResponse = browser.get(path)
            assertEquals(
                "default-src 'none'; style-src 'self'; script-src 'self'; connect-src 'self'; img-src 'self'; form-action 'self' ${gitHub.url}; base-uri 'none'; frame-ancestors 'none'",
                answer.header("Content-Security-Policy"), path,
            )
            assertEquals(listOf("nosniff") to listOf("same-origin"), answer.headers("X-Content-Type-Options") to answer.headers("Referrer-Policy"), path)
        }
    }

    @Test
    @DisplayName("App을 설치하고 돌아오면 그 사람의 token으로 확인한 설치만 그 workspace에 연결한다")
    fun connectsInstallation() {
        browser.logIn()
        userGitHub.add(11)

        val page: String = browser.get("/ui/installations/new").location
        assertTrue(page.startsWith("${gitHub.url}/apps/my-ade/installations/new?state="), page)
        val done: RawResponse = browser.get("/ui/installations/callback?installation_id=11&setup_action=install&state=${page.substringAfter("state=")}")

        assertEquals("/ui/projects/import?installation=11", done.location)
        assertEquals(jdbcClient.sql("select id from workspace").query(String::class.java).single(), workspaceOf(11))
        assertTrue(userGitHub.usedTokens.single() in gitHub.tokens)
        assertEquals("account-11 (설치 11)", jdbcClient.sql("select detail from project_audit").query(String::class.java).single())
    }

    @Test
    @DisplayName("이미 쓴 state, 지어낸 state, 다른 session의 state, 바꾼 설치의 id는 거절하고 아무것도 저장하지 않는다")
    fun refusesForgedInstallation() {
        browser.logIn()
        val other = RawBrowser(port, HOST).also { it.logIn() }
        userGitHub.add(11)
        fun refused(from: RawBrowser, query: String) {
            val answer: RawResponse = from.get("/ui/installations/callback?$query")
            assertTrue(answer.status == 403 && "ADE-054" in answer.body, "$query $answer")
        }

        refused(browser, "installation_id=11&setup_action=install")
        val state: String = browser.state()
        refused(browser, "installation_id=11&setup_action=install&state=forged")
        refused(other, "installation_id=11&setup_action=install&state=$state")
        // 볼 수 없는 설치의 id로 바꾸었다. state는 여기서 쓰였다.
        refused(browser, "installation_id=12&setup_action=install&state=$state")
        refused(browser, "installation_id=11&setup_action=install&state=$state")
        assertEquals(0 to 0, count("github_installation") to count("project_audit"))

        // 다른 workspace가 연결한 설치는 옮기지 않는다. 그 행도 그대로다.
        jdbcClient.sql("insert into workspace (id, name, created_at) values ('wsp_other', 'other', now(6))").update()
        installationRepository.save(GitHubInstallation(11, 11, "before", InstallationStatus.ACTIVE, emptyMap()), Instant.EPOCH)
        installationRepository.assign(11, WorkspaceId("wsp_other"))
        refused(browser, "installation_id=11&setup_action=install&state=${browser.state()}")
        assertEquals("wsp_other" to "before", workspaceOf(11) to installationRepository.find(11)?.accountLogin)
    }

    @Test
    @DisplayName("조직의 승인을 기다리거나 설치하지 않고 돌아왔으면 그렇게 알려 준다")
    fun explainsUnfinishedInstallation() {
        browser.logIn()
        assertTrue("승인을 기다립니다" in browser.get("/ui/installations/callback?setup_action=request&state=${browser.state()}").body)
        assertTrue("설치하지 않았습니다" in browser.get("/ui/installations/callback?state=${browser.state()}").body)
        assertEquals(400, browser.get("/ui/installations/callback?installation_id=x&state=${browser.state()}").status)
        assertEquals(0, count("github_installation"))
    }

    @Test
    @DisplayName("GitHub token의 기한이 지나면 새로 받아 쓰고, 받지 못하면 다시 로그인하게 한다")
    fun renewsToken() {
        gitHub.expiresIn = 30
        browser.logIn()
        gitHub.expiresIn = 28_800
        // 앞의 refresh token은 한 번만 쓸 수 있다. 여러 요청이 함께 와도 한 번만 새로 받는다.
        val statuses: List<Int> = Executors.newFixedThreadPool(8).use { pool ->
            (1..8).map { pool.submit<Int> { RawBrowser(port, HOST).also { it.cookies += browser.cookies }.get("/ui/installations/callback?setup_action=request").status } }.map { it.get() }
        }
        assertEquals(List(8) { 200 }, statuses)
        repeat(2) { browser.connect(11) }
        assertEquals(listOf("authorization_code", "refresh_token"), gitHub.exchanges.map { it["grant_type"] })
        assertEquals(1, userGitHub.usedTokens.distinct().size)

        gitHub.expiresIn = 30
        browser.logIn()
        gitHub.refusesRefresh = true
        assertEquals("/login?error=ADE-050", browser.connect(11).location)
        // 다시 로그인하면 된다.
        gitHub.expiresIn = null
        assertEquals("/", browser.logIn().location)
        assertEquals(403, browser.connect(11).status)
    }

    @Test
    @DisplayName("GitHub의 token과 App의 비밀은 로그와 화면에 나오지 않는다")
    fun hidesTokens(output: CapturedOutput) {
        gitHub.expiresIn = 30
        browser.logIn()
        browser.connect(11)
        val shown: String = output.all + browser.get("/ui/tasks") + browser.get("/api/v1/session")
        assertTrue(gitHub.tokens.size >= 4)
        (gitHub.tokens + FakeLoginServer.CLIENT_SECRET).forEach { assertFalse(it in shown, "token이 드러났다") }
    }

    // 로그인 버튼을 눌러 GitHub에서 돌아올 주소까지만 받는다.
    private fun RawBrowser.callback(): String = authorize(get("/oauth2/authorization/github").location)

    private fun RawBrowser.state(): String = get("/ui/installations/new").location.substringAfter("state=")

    private fun RawBrowser.connect(id: Long): RawResponse = get("/ui/installations/callback?installation_id=$id&setup_action=install&state=${state()}")

    private fun rows(): List<String> = jdbcClient.sql(
        "select concat_ws(' ', u.id, u.github_user_id, u.login, m.workspace_id, m.role, u.created_at) from ade_user u join workspace_member m on m.user_id = u.id join workspace w on w.id = m.workspace_id",
    ).query(String::class.java).list().filterNotNull()

    private fun count(table: String): Int = jdbcClient.sql("select count(*) from $table").query(Int::class.java).single()

    private fun workspaceOf(id: Long): String = jdbcClient.sql("select workspace_id from github_installation where id = ?").param(id).query(String::class.java).single()

    companion object {
        private const val HOST = "ade.example.com"
        private val gitHub = FakeLoginServer()

        @JvmStatic
        @DynamicPropertySource
        fun settings(registry: DynamicPropertyRegistry) {
            registry.add("ade.app.web-url") { gitHub.url }
            registry.add("ade.github.api-url") { gitHub.url }
        }

        @JvmStatic
        @AfterAll
        fun stop() = gitHub.close()
    }
}
