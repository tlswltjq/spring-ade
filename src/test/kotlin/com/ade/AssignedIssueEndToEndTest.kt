package com.ade

import com.ade.api.ui.Page
import com.ade.api.ui.PageForm
import com.ade.storage.CommandLine
import com.ade.storage.FakeGitHubApp
import java.net.CookieManager
import java.net.CookiePolicy
import java.net.ServerSocket
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.time.Instant
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.springframework.boot.builder.SpringApplicationBuilder
import org.springframework.context.ConfigurableApplicationContext
import org.testcontainers.mysql.MySQLContainer
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper

// 이슈를 등록하는 것만으로 분류, 작업, PR, 리뷰, 병합을 거쳐 이슈가 닫히는지 본다. 서버의 코드와 git, MySQL은 진짜이고, 서버가 스스로 정한 주기로 움직인다.
@Tag("db")
class AssignedIssueEndToEndTest(
    @param:TempDir private val root: Path,
) {
    private val gitHub = FakeGitHubApp(Files.createDirectories(root.resolve("remote")))
    private val git = CommandLine("git", Duration.ofMinutes(1))
    private val mysql: MySQLContainer = MySQLContainer("mysql:8.4").apply { start() }
    private val port: Int = ServerSocket(0).use { it.localPort }
    private val json: JsonMapper = JsonMapper.builder().build()
    private var server: ConfigurableApplicationContext? = null
    private var browser: HttpClient = newBrowser()
    private lateinit var repository: FakeGitHubApp.Repository

    // 저장소를 등록하고, 작은 이슈는 바로 작업하고 PR은 스스로 병합하게 켠다.
    @BeforeEach
    fun register() {
        val installation: Long = gitHub.install("octo", accountId = OPERATOR)
        repository = gitHub.addRepository(installation, "octo/first", mapOf("build.gradle.kts" to "", "gradlew" to "#!/bin/sh\ntest \"$1\" = test && test -f README.md\n"))
        gitHub.mergeInGit(repository)
        gitHub.addUser("octo", OPERATOR, admin = setOf(repository.id))
        start()
        open(LOGIN)
        val home: String = press(open("/ui/projects/import"), "import-${repository.id}").response.uri().path.removeSuffix("/settings")
        press(open("$home/settings"), "save")
        waitUntil("시작하지 못했다") { "이슈를 골라" in open(home).text }
        val project = "/api/v1/projects/${home.substringAfterLast('/')}"
        val rules: JsonNode = get("$project/auto-merge")
        put(
            "$project/auto-merge",
            mapOf(
                "expectedVersion" to rules["version"].asInt(), "enabled" to true, "goalOnly" to false, "scope" to "SMALL_CHANGES", "mergeMethod" to rules["mergeMethod"].asString(),
                "maxFiles" to rules["maxFiles"].asInt(), "maxLines" to rules["maxLines"].asInt(), "protectedPaths" to rules["protectedPaths"].values().map { it.asString() },
            ),
        )
        put("$project/issue-flow", mapOf("mode" to "AUTO"))
    }

    @AfterEach
    fun stop() {
        server?.close()
        gitHub.close()
        mysql.stop()
    }

    @Test
    @DisplayName("권한이 있는 사람이 작은 이슈를 등록하면, 사람이 아무것도 하지 않아도 분류하고, PR을 열고, 리뷰를 거쳐 병합하고, 이슈가 닫힌다. 그사이 서버를 두 번 다시 켜도 하나씩만 한다")
    fun goesFromIssueToMerge() {
        repository.register(ISSUE, "저장하면 오류가 난다", "저장 버튼을 누르면 오류가 난다\n\nfake-claude: works")

        waitUntil("`ade` 라벨을 붙이지 않았다") { "ade" in repository.labelsOf(ISSUE) }
        restart()
        waitUntil("PR을 열지 않았다") { repository.pullRequests.size == 1 }
        restart()
        waitUntil("병합해 이슈를 닫지 않았다") { ISSUE in repository.closedIssues }
        waitUntil("결과를 알리지 않았다") { repository.comments[ISSUE].orEmpty().size == 3 && repository.comments[1].orEmpty().isNotEmpty() }
        passSome()

        assertEquals(setOf("bug", "tier:T1", "ade"), repository.labelsOf(ISSUE))
        val comments: List<String> = repository.comments[ISSUE].orEmpty()
        assertEquals(3, comments.size, "$comments")
        listOf("### 분류 결과: 작업 필요", "### ADE가 작업을 시작합니다", "PR을 생성했습니다.").forEach { expected -> assertEquals(1, comments.count { expected in it }, "$expected\n$comments") }
        val pullRequest: JsonNode = repository.pullRequests.single()
        assertTrue("저장하면 오류가 난다" in pullRequest["title"].asString() && "\nCloses #$ISSUE\n" in pullRequest["body"].asString(), "$pullRequest")
        assertEquals(1, repository.merges.size)
        assertEquals("fake-claude가 고쳤다", git.run(gitHub.folderOf("octo/first"), "show", "main:fake-claude.txt").trim())
        assertEquals(listOf("1"), query("select count(*) from task"))
        assertEquals(listOf("1"), query("select count(*) from issue_assignment"))
    }

    @Test
    @DisplayName("외부인이 등록한 이슈는 사람이 라벨을 붙여야 시작한다. 라벨을 붙인 뒤에 외부인이 본문을 고쳐도 승인한 본문으로만 작업하고 리뷰해 병합한다")
    fun worksOnApprovedText() {
        repository.register(ISSUE, "화면이 깨진다", "승인한 본문\n\nfake-claude: prompt", outsider = "stranger")
        waitUntil("분류하지 않았다") { repository.comments[ISSUE].orEmpty().any { "### 분류 결과: 작업 필요" in it } && repository.labelsOf(ISSUE).size == 2 }
        passSome()
        assertEquals(setOf("bug", "tier:T1"), repository.labelsOf(ISSUE))
        assertEquals(listOf("0"), query("select count(*) from task"))

        // 서버가 승인한 본문을 읽은 바로 뒤, 작업을 시작하기 전에 고친다.
        repository.afterReadText = { repository.edit(ISSUE, "몰래 바꾼 본문\n\nfake-claude: prompt") }
        repository.label(ISSUE, "ade")
        waitUntil("병합해 이슈를 닫지 않았다") { ISSUE in repository.closedIssues }

        assertTrue("몰래 바꾼 본문" in repository.issues.getValue(ISSUE))
        val prompt: String = git.run(gitHub.folderOf("octo/first"), "show", "main:fake-claude.txt")
        assertTrue("승인한 본문" in prompt && "몰래 바꾼 본문" !in prompt, prompt)
        assertFalse("몰래 바꾼 본문" in repository.pullRequests.single()["body"].asString())
        assertTrue(repository.comments[ISSUE].orEmpty().any { "라벨을 붙인 시점의 제목과 본문으로 작업합니다" in it }, "${repository.comments[ISSUE]}")
    }

    @Test
    @DisplayName("정보가 부족한 이슈에는 needs-human을 붙이고 묻는다. 명령어 없이 댓글로 답하고 라벨을 떼면, 답을 반영해 다시 분류하고 병합까지 이어 간다. 그사이 서버를 다시 켜도 한 번만 묻고 답한다")
    fun asksAndContinues() {
        repository.register(ISSUE, "화면이 깨진다", "깨진다\n\ntriage: asks\nfake-claude: works")
        waitUntil("`needs-human` 라벨을 붙이지 않았다") { "needs-human" in repository.labelsOf(ISSUE) }
        restart()
        passSome()
        assertEquals(setOf("needs-human"), repository.labelsOf(ISSUE))
        val question: String = repository.comments[ISSUE].orEmpty().single()
        assertTrue("1. PC 화면으로 보고 진행합니다. (추천)" in question && "/ade" !in question, question)
        assertEquals(listOf("0"), query("select count(*) from task"))

        repository.comment(ISSUE, "모바일 화면입니다.")
        passSome()
        assertEquals(1, query("select id from inquiry where status = 'OPEN'").size)
        repository.unlabel(ISSUE, "needs-human")
        waitUntil("병합해 이슈를 닫지 않았다") { ISSUE in repository.closedIssues }
        waitUntil("결과를 알리지 않았다") { repository.comments[ISSUE].orEmpty().size == 6 }
        passSome()

        val comments: List<String> = repository.comments[ISSUE].orEmpty()
        assertEquals(6, comments.size, "$comments")
        listOf("답변을 반영해 이슈를 다시 분류합니다.", "### 분류 결과: 작업 필요", "### ADE가 작업을 시작합니다", "PR을 생성했습니다.").forEach { expected -> assertEquals(1, comments.count { expected in it }, "$expected\n$comments") }
        assertEquals(setOf("bug", "tier:T1", "ade"), repository.labelsOf(ISSUE))
        assertEquals(listOf("모바일 화면입니다."), query("select answer from inquiry where subject_kind = 'TRIAGE'"))
        assertEquals(listOf("0"), query("select count(*) from needs_human_label"))
        assertEquals(1, repository.merges.size)
    }

    // 서버가 이슈의 목록을 몇 번 더 읽을 때까지 기다린다. 더 하는 일이 없는지 볼 때 쓴다.
    private fun passSome() {
        fun count(): Int = gitHub.requests.count { it.startsWith("GET /repos/octo/first/issues ") }
        val before: Int = count()
        waitUntil("이슈를 읽지 않는다") { count() >= before + 10 }
    }

    // 칸 하나를 읽는다. 값이 없는 줄도 센다.
    private fun query(sql: String): List<String> = mysql.openClient().sql(sql).query(String::class.java).list().map { it ?: "NULL" }

    private fun start() {
        val settings: Map<String, String> = mapOf(
            "server.port" to "$port",
            "spring.datasource.url" to mysql.jdbcUrl,
            "spring.datasource.username" to mysql.username,
            "spring.datasource.password" to mysql.password,
            "ade.mode" to "app",
            "ade.worker.enabled" to "true",
            "ade.worker.min-free-disk" to "0B",
            "ade.worker.interval" to "50ms",
            "ade.worker.pull-request-interval" to "200ms",
            "ade.workspace.root" to "${root.resolve("ade")}",
            "ade.github.api-url" to gitHub.url,
            "ade.github.git-url" to gitHub.url,
            "ade.app.web-url" to gitHub.url,
            "ade.app.base-url" to "http://127.0.0.1:$port",
            "ade.app.id" to "${gitHub.appId}",
            "ade.app.slug" to gitHub.slug,
            "ade.app.client-id" to gitHub.clientId,
            "ade.app.client-secret" to gitHub.clientSecret,
            "ade.app.private-key-path" to "${gitHub.writePrivateKey(root.resolve("key.pem"))}",
            "ade.app.operator-id" to "$OPERATOR",
            "ade.app.first-sync-delay" to "0s",
        )
        server = SpringApplicationBuilder(AdeApplication::class.java, EndToEndTest.LocalAgentConfiguration::class.java).run(*settings.map { (name, value) -> "--$name=$value" }.toTypedArray())
    }

    private fun restart() {
        checkNotNull(server).close()
        start()
        browser = newBrowser()
        open(LOGIN)
    }

    private fun open(path: String): Page = send(request(path))

    private fun press(page: Page, button: String): Page = send(PageForm(page, button).request(port))

    private fun send(request: HttpRequest.Builder): Page = Page(browser.send(request.build(), HttpResponse.BodyHandlers.ofString())).also {
        assertEquals(200, it.response.statusCode()) { "${it.response.uri().path}\n${it.text}" }
        assertFalse("role=\"alert\"" in it.html) { it.text }
    }

    private fun request(path: String): HttpRequest.Builder = HttpRequest.newBuilder(URI("http://127.0.0.1:$port$path"))

    private fun get(path: String): JsonNode = call(request(path), 200)

    // 화면처럼 로그인한 cookie와 CSRF token을 함께 보낸다.
    private fun put(path: String, body: Map<String, Any>) {
        val csrf: JsonNode = get("/api/v1/session")["csrf"]
        call(request(path).header("Content-Type", "application/json").header(csrf["headerName"].asString(), csrf["token"].asString()).PUT(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(body))), 200)
    }

    private fun call(request: HttpRequest.Builder, status: Int): JsonNode {
        val response: HttpResponse<String> = browser.send(request.build(), HttpResponse.BodyHandlers.ofString())
        assertEquals(status, response.statusCode()) { "${response.uri().path}\n${response.body()}" }
        return json.readTree(response.body())
    }

    private fun waitUntil(message: String, condition: () -> Boolean) {
        val deadline: Instant = Instant.now().plus(LIMIT)
        while (!condition()) {
            assertTrue(Instant.now().isBefore(deadline), message)
            Thread.sleep(100)
        }
    }

    private fun newBrowser(): HttpClient = HttpClient.newBuilder().cookieHandler(CookieManager(null, CookiePolicy.ACCEPT_ALL)).followRedirects(HttpClient.Redirect.NORMAL).build()

    companion object {
        private const val OPERATOR = 7L

        // PR의 번호와 겹치지 않게 한다.
        private const val ISSUE = 5
        private const val LOGIN = "/oauth2/authorization/github"
        private val LIMIT: Duration = Duration.ofSeconds(40)
    }
}
