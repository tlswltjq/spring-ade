package com.ade

import com.ade.api.ui.Page
import com.ade.api.ui.PageForm
import com.ade.storage.CommandLine
import com.ade.storage.FakeGitHubApp
import com.ade.storage.FakeRepository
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
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.springframework.boot.builder.SpringApplicationBuilder
import org.springframework.context.ConfigurableApplicationContext
import org.testcontainers.mysql.MySQLContainer

// GitHub App으로 켠 서버를 처음 쓰는 사람이 하는 일을 browser로 차례대로 한다. 서버의 코드와 git, MySQL은 진짜다. webhook은 받지 않는다.
// 바꾼 것은 셋이다. claude는 가짜 script, container는 바로 실행, GitHub는 이 컴퓨터의 HTTP 서버(FakeGitHubApp)다.
@Tag("db")
class AppEndToEndTest(
    @param:TempDir private val root: Path,
) {
    private val gitHub = FakeGitHubApp(Files.createDirectories(root.resolve("remote")))
    private val git = CommandLine("git", Duration.ofMinutes(1))
    private val mysql: MySQLContainer = MySQLContainer("mysql:8.4").apply { start() }
    private val port: Int = ServerSocket(0).use { it.localPort }
    private var server: ConfigurableApplicationContext? = null
    private var browser: HttpClient = newBrowser()

    @AfterEach
    fun stop() {
        server?.close()
        gitHub.close()
        mysql.stop()
    }

    @Test
    @DisplayName("로그인하고, 저장소를 가져와 설정을 확인하고, 화면에서 고른 이슈와 이슈에 쓴 댓글로 PR을 받는다. 그사이 서버를 다시 켜도 이어지고, 일하는 중에 다른 저장소를 더할 수 있다")
    fun goesFromLoginToPullRequest() {
        val installation: Long = gitHub.install("octo", accountId = OPERATOR)
        val repository: FakeGitHubApp.Repository = gitHub.addRepository(installation, "octo/first", GRADLE)
        val hidden: FakeGitHubApp.Repository = gitHub.addRepository(installation, "octo/not-chosen")
        val second: FakeGitHubApp.Repository = gitHub.addRepository(installation, "octo/second", GRADLE)
        gitHub.addUser("octo", OPERATOR, admin = setOf(repository.id, hidden.id, second.id))
        repository.issues[1] = "첫 일\n\nfake-claude: success"
        repository.issues[2] = "둘째 일\n\nfake-claude: success"
        repository.issues[3] = "오래 걸리는 일\n\nfake-claude: slow"
        second.issues[1] = "다른 저장소의 일\n\nfake-claude: success"
        val folder: Path = gitHub.folderOf("octo/first")

        start()
        assertTrue("GitHub로 로그인" in open("/").html)
        open(LOGIN)
        // 에이전트를 만들지 않아도 서버가 등록한 기본 에이전트가 맡는다.
        assertTrue("kotlin-backend" in open("/ui/agents").text)

        // 저장소 하나만 가져온다. 여기까지는 저장소의 명령을 실행하지 않는다.
        val home: String = press(open("/ui/projects/import"), "import-${repository.id}").response.uri().path.removeSuffix("/settings")
        assertTrue("octo/first" in open("/ui/projects").text)
        assertTrue("아직 시작하지 않았습니다." in open(home).text)

        // 끄고 켜면 로그인은 다시 하지만 등록한 것은 그대로다.
        restart()
        // 저장소를 읽어 채운 설정 그대로 시작한다. 확인이 통과하면 저절로 일을 맡을 수 있다.
        val settings: Page = open("$home/settings")
        assertTrue("./gradlew test" in settings.text, settings.text)
        assertEquals(home, press(settings, "save").response.uri().path)
        waitFor(home) { "이슈를 골라" in it.text }

        // 이슈를 골라 맡긴다.
        val task: Page = press(open("$home/issues/1"), "task-submit", "instruction" to "README도 고친다")
        val first: String = task.response.uri().path
        waitFor(first) { "/octo/first/pull/1" in it.html }
        assertEquals("main true", repository.pullRequests.single().let { "${it["base"].asString()} ${"이슈 #1" in it["title"].asString()}" })

        // 이슈의 댓글로도 맡긴다. 통지를 받지 않으므로 서버가 스스로 읽는다. 맡긴 뒤 서버를 다시 켜도 한 번만 한다.
        repository.comment(2, "/ade")
        waitUntil("댓글로 맡긴 작업의 PR이 열리지 않았다") { repository.pullRequests.size == 2 }
        restart()
        waitUntil("답을 달지 않았다") { repository.comments[2].orEmpty().size >= 2 }
        assertEquals(2, repository.pullRequests.size)

        val branches: List<String> = repository.pullRequests.map { it["head"].asString() }
        branches.forEach { assertEquals("fake-claude.txt", git.run(folder, "diff", "--name-only", "main", it).trim()) }
        // 커밋이 App의 봇 계정으로 표시된다.
        val bot = "${gitHub.slug}[bot]"
        branches.forEach { assertEquals("$bot ${FakeRepository.BOT_ID}+$bot@users.noreply.github.com", git.run(folder, "log", "-1", "--format=%an %ae", it).trim()) }
        assertEquals("main", git.run(gitHub.folderOf("octo/not-chosen"), "for-each-ref", "--format=%(refname:short)", "refs/heads").trim())

        // 사람이 병합한 것도 스스로 알아챈다.
        repository.changes[1] = mapOf("merged_at" to "2100-01-01T00:00:00Z", "closed_at" to "2100-01-01T00:00:00Z")
        waitFor(first) { "병합됨" in it.text }

        // 첫 저장소의 작업이 도는 동안 서버를 다시 켜지 않고 다른 저장소를 더한다. 하던 작업은 그대로 돌고, 끝나면 새 저장소의 일을 한다.
        val slow: String = press(open("$home/issues/3"), "task-submit").response.uri().path
        waitFor(slow) { "실행 중" in it.text }
        // 첫 화면에 어느 저장소의 어떤 이슈인지 보인다. 화면에서 연 적이 없는 이슈의 제목은 서버가 스스로 읽는다.
        waitFor("/ui/projects") { page -> listOf("#3 제목 first 실행 중", "PR을 검토하고 병합해 주세요 first #2 제목").all { row -> page.lines.any { it.startsWith(row) } } }
        val other: String = press(open("/ui/projects/import"), "import-${second.id}").response.uri().path.removeSuffix("/settings")
        press(open("$other/settings"), "save")
        waitFor(other) { "이슈를 골라" in it.text }
        val next: String = press(open("$other/issues"), "submit-1").href("issue-1").let { open(it) }.let { page -> checkNotNull(Regex("/ui/tasks/tsk_[0-9a-f]+").find(page.html)).value }
        assertTrue("실행 중" in open(slow).text)
        press(open(slow), "cancel")
        waitFor(next) { "/octo/second/pull/1" in it.html }
        assertEquals(listOf(2, 1), listOf(repository.pullRequests.size, second.pullRequests.size))

        // App의 token은 그때그때 받은 것만 쓰고, 기록과 작업 공간에 남기지 않는다.
        assertTrue(repository.authorizations.all { it.orEmpty().startsWith("Bearer ghs_") }, "${repository.authorizations.size}")
        val dump: String = mysql.dump()
        assertTrue("octo/first" in dump)
        val left: List<Path> = Files.walk(root.resolve("ade")).use { paths -> paths.filter { Files.isRegularFile(it) }.toList() }
        gitHub.issuedTokens.forEach { token ->
            assertFalse(token in dump)
            left.forEach { assertFalse(token in Files.readAllBytes(it).toString(Charsets.ISO_8859_1), "$it") }
        }
    }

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

    private fun open(path: String): Page = send(HttpRequest.newBuilder(URI("http://127.0.0.1:$port$path")))

    // 버튼을 누르고, 옮겨 간 화면을 돌려준다.
    private fun press(page: Page, button: String, vararg changes: Pair<String, String>): Page = send(PageForm(page, button).request(port, *changes))

    private fun send(request: HttpRequest.Builder): Page = Page(browser.send(request.build(), HttpResponse.BodyHandlers.ofString())).also {
        assertEquals(200, it.response.statusCode()) { "${it.response.uri().path}\n${it.text}" }
        assertFalse("role=\"alert\"" in it.html) { it.text }
    }

    private fun waitFor(path: String, condition: (Page) -> Boolean): Page {
        var page: Page = open(path)
        waitUntil("기다린 화면이 아니다: $path") { condition(page) || open(path).also { page = it }.let(condition) }
        return page
    }

    private fun waitUntil(message: String, condition: () -> Boolean) {
        val deadline: Instant = Instant.now().plus(Duration.ofSeconds(30))
        while (!condition()) {
            assertTrue(Instant.now().isBefore(deadline), message)
            Thread.sleep(100)
        }
    }

    private fun newBrowser(): HttpClient = HttpClient.newBuilder().cookieHandler(CookieManager(null, CookiePolicy.ACCEPT_ALL)).followRedirects(HttpClient.Redirect.NORMAL).build()

    companion object {
        private const val OPERATOR = 7L

        // 서버가 읽고 ./gradlew test를 제안할 저장소. gradlew는 README가 있는지만 본다.
        private val GRADLE: Map<String, String> = mapOf("build.gradle.kts" to "", "gradlew" to "#!/bin/sh\ntest \"$1\" = test && test -f README.md\n")
        private const val LOGIN = "/oauth2/authorization/github"
    }
}
