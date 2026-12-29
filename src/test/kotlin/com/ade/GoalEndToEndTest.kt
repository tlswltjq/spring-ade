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
import java.util.concurrent.atomic.AtomicInteger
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
import org.springframework.dao.PessimisticLockingFailureException
import org.testcontainers.mysql.MySQLContainer
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper

// 저장소를 등록한 뒤 지시 하나만 적으면 이슈로 나누고, PR을 열고, 병합하고, 끝났는지 본다. 서버의 코드와 git, MySQL은 진짜다.
// 가짜 GitHub도 병합하면 git의 main을 옮긴다. 그래서 둘째 바퀴의 나누는 agent는 정말 병합된 코드를 보고 끝났다고 한다.
@Tag("db")
class GoalEndToEndTest(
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
    private lateinit var home: String
    private lateinit var goals: String

    @BeforeEach
    fun register() {
        val installation: Long = gitHub.install("octo", accountId = OPERATOR)
        repository = gitHub.addRepository(installation, "octo/first", mapOf("build.gradle.kts" to "", "gradlew" to "#!/bin/sh\ntest \"$1\" = test && test -f README.md\n"))
        gitHub.mergeInGit(repository)
        gitHub.addUser("octo", OPERATOR, admin = setOf(repository.id))
        start()
        open(LOGIN)
        home = press(open("/ui/projects/import"), "import-${repository.id}").response.uri().path.removeSuffix("/settings")
        press(open("$home/settings"), "save")
        waitUntil("시작하지 못했다") { "이슈를 골라" in open(home).text }
        send(PageForm(open("$home/auto-merge"), "mode-save").request(port, "mode" to "MERGE"))
        send(PageForm(open("$home/auto-merge"), "save").request(port, "scope" to "SMALL_CHANGES"))
        goals = "/api/v1/projects/${home.substringAfterLast('/')}/goals"
    }

    @AfterEach
    fun stop() {
        server?.close()
        gitHub.close()
        mysql.stop()
    }

    @Test
    @DisplayName("지시 하나를 적으면 이슈 둘로 나누고, 차례로 PR을 열어 병합하고, 병합된 코드를 보고 끝낸다. 그사이 서버를 세 번 다시 켜고 이슈를 만든 답을 한 번 잃어도 하나씩만 만든다")
    fun goesFromInstructionToDone() {
        // 이슈를 만들라는 두 번째 요청, 곧 첫째로 나눈 이슈의 답을 잃는다.
        val asked = AtomicInteger()
        repository.afterCreateIssue = { asked.incrementAndGet() != 2 }

        val body = """{"instruction":"fake-claude.txt에 두 줄을 더한다\nfake-claude: goal"}"""
        val goal: String = "$goals/${call(post(goals, body, "Idempotency-Key" to "one"), 201)["id"].asString()}"
        // 버튼을 두 번 눌러도 하나다.
        call(post(goals, body, "Idempotency-Key" to "one"), 200)

        // 나누는 agent가 도는 동안 끄고 켠다.
        waitFor(goal) { it["rounds"].values().singleOrNull()?.get("taskStatus")?.asString() == "RUNNING" }
        restart()
        waitUntil("나눈 이슈를 만들지 않았다") { repository.createdIssues.size == 2 }
        // 만들어졌는지 모르는 채로 끄고 켠다. 2분이 지난 것으로 하고 찾게 한다.
        restart()
        assertEquals(2, repository.createdIssues.size)
        waitUntil("만든 이슈를 찾지 못했다") {
            // 서버가 같은 줄을 고치고 있으면 교착으로 실패할 수 있다. 다음 번에 다시 한다.
            try {
                mysql.openClient().sql("update goal_issue set issue_requested_at = issue_requested_at - interval 3 minute where issue_number is null and issue_requested_at > now(6) - interval 2 minute").update()
            } catch (e: PessimisticLockingFailureException) {
                return@waitUntil false
            }
            repository.createdIssues.size == 3
        }

        waitFor(goal) { it["issues"].values().first()["state"].asString() == "DONE" }
        restart()
        val done: JsonNode = waitFor(goal) { it["status"].asString() !in setOf("ACTIVE") }

        assertEquals("DONE", done["status"].asString(), "$done")
        assertEquals(listOf("ISSUES", "DONE"), done["rounds"].values().map { it["outcome"].asString() })
        assertEquals(listOf("첫 줄을 더한다 DONE []", "둘째 줄을 더한다 DONE [1]"), done["issues"].values().map { "${it["title"].asString()} ${it["state"].asString()} ${it["after"]}" })
        assertEquals("true fake-claude.txt:2 둘째 줄이 있다", done["requirements"].values().single().let { "${it["isMet"].asBoolean()} ${it["evidence"].values().single().asString()}" })
        // 사람은 지시만 적었다.
        assertEquals("2 2 2 0 0 0", done["results"].let { results -> listOf("issues", "merged", "mergedByServer", "answers", "mergedByPerson", "requests").joinToString(" ") { results[it].asString() } })
        assertEquals(0, done["questions"].size())

        // Goal의 이슈 하나와 나눈 이슈 둘, PR 둘뿐이다.
        assertEquals(setOf(101, 102, 103), repository.createdIssues.toSet())
        assertEquals(3, asked.get())
        // 이슈의 제목은 따로 읽어, 그 전에 PR을 열면 번호만 있다.
        val titles: List<String> = repository.pullRequests.map { it["title"].asString() }
        assertEquals(2, titles.size)
        assertTrue(titles[0] in setOf("첫 줄을 더한다 (이슈 #102)", "이슈 #102 작업") && titles[1] in setOf("둘째 줄을 더한다 (이슈 #103)", "이슈 #103 작업"), "$titles")
        assertEquals(listOf("1", "2"), repository.merges.map { it.substringBefore(' ') })
        assertEquals("2", git.run(gitHub.folderOf("octo/first"), "show", "main:fake-claude.txt").trim().lines().size.toString())
        waitUntil("끝난 이슈를 닫지 않았다") { repository.closedIssues == setOf(101, 102, 103) }
        waitUntil("끝난 것을 알리지 않았다") { repository.comments[101].orEmpty().any { "**목표를 완료했습니다.**" in it && "- 병합한 PR: #1, #2 (ADE가 2개)" in it } }
        assertEquals(1, repository.comments[101].orEmpty().size)
        assertTrue("목표: #101" in repository.issues.getValue(102) && "## 완료 조건" in repository.issues.getValue(102), repository.issues.getValue(102))
    }

    @Test
    @DisplayName("화면에서 시작한다. 나누는 agent가 물으면 Goal의 이슈에 질문을 달고 기다린다. 화면에서 답하면 그 답으로 이어서 끝낸다")
    fun asksAndContinues() {
        val screen: String = send(PageForm(open(home), "run").request(port, "instruction" to "두 줄을 더한다\r\nfake-claude: goal-asks")).response.uri().path
        val goal = "$goals/${screen.substringAfterLast('/')}"
        val asking: JsonNode = waitFor(goal) { it["status"].asString() == "ASKING" }
        val question: JsonNode = asking["questions"].values().single()
        assertEquals("OPEN 파일의 이름을 무엇으로 할까", "${question["status"].asString()} ${question["question"].asString()}")
        waitUntil("질문을 이슈에 달지 않았다") { repository.comments[101].orEmpty().any { "파일의 이름을 무엇으로 할까" in it } }
        assertEquals(setOf(101), repository.createdIssues.toSet())
        restart()

        assertEquals(screen, send(PageForm(open(screen), "inquiry-${question["id"].asLong()}-send").request(port, "option" to "1")).response.uri().path)
        val done: JsonNode = waitFor(goal) { it["status"].asString() == "DONE" }
        assertEquals(listOf("QUESTION", "ISSUES", "DONE"), done["rounds"].values().map { it["outcome"].asString() })
        assertEquals("2 1 0", done["results"].let { "${it["mergedByServer"].asInt()} ${it["answers"].asInt()} ${it["failedAttempts"].asInt()}" })
        assertEquals(3, repository.createdIssues.size)
        assertEquals(2, repository.pullRequests.size)
        assertTrue(open(screen).lines.containsAll(listOf("완료", "ADE가 병합 2", "직접 병합 0", "내 답변 1")))
    }

    @Test
    @DisplayName("PR이 열린 뒤 이슈의 댓글로 지시를 바꾸면 그 PR을 닫고 까닭을 적는다. 새로 나눈 것만 병합하고 끝낸다. 다른 목표는 댓글로 멈춘다")
    fun revisesByComment() {
        // 첫 PR이 병합되지 않게 둔다.
        repository.mergeableStateOf = { "blocked" }
        val goal: String = "$goals/${call(post(goals, """{"instruction":"fake-claude.txt에 두 줄을 더한다\nfake-claude: goal-revised"}""", "Idempotency-Key" to "one"), 201)["id"].asString()}"
        waitUntil("PR을 열지 않았다") { repository.pullRequests.size == 1 }

        repository.comment(101, "/ade 한 줄만 둔다")
        waitUntil("앞의 PR을 닫지 않았다") { "closed_at" in repository.changes[1].orEmpty() }
        // 이슈를 만드는 사이에 끄면 만들어졌는지 몰라 2분을 기다린다.
        waitUntil("새로 나눈 이슈를 만들지 않았다") { get(goal)["issues"].values().any { it["title"].asString() == "한 줄만 더한다" && !it["issueUrl"].isNull } }
        restart()
        repository.mergeableStateOf = { "clean" }
        val done: JsonNode = waitFor(goal) { it["status"].asString() !in setOf("ACTIVE") }

        assertEquals("DONE", done["status"].asString(), "$done")
        assertEquals(listOf("첫 줄을 더한다 WITHDRAWN", "둘째 줄을 더한다 WITHDRAWN", "한 줄만 더한다 DONE"), done["issues"].values().map { "${it["title"].asString()} ${it["state"].asString()}" })
        assertEquals("한 줄만 둔다 2", done["addedInstructions"].values().single().let { "${it["text"].asString()} ${it["round"].asInt()}" })
        assertEquals(listOf("fake-claude.txt에 한 줄이 있다"), done["requirements"].values().map { it["text"].asString() })
        assertEquals(listOf("2"), repository.merges.map { it.substringBefore(' ') })
        assertEquals("1", git.run(gitHub.folderOf("octo/first"), "show", "main:fake-claude.txt").trim().lines().size.toString())
        waitUntil("나눈 이슈를 닫지 않았다") { repository.closedIssues == setOf(101, 102, 103, 104) }
        assertEquals(setOf(102, 103), repository.notPlannedIssues.toSet())
        waitUntil("닫은 까닭을 적지 않았다") { repository.comments[1].orEmpty().any { "한 줄만 둔다" in it } }
        assertEquals(1, repository.comments[1].orEmpty().size, "${repository.comments[1]}")
        assertEquals(1, repository.comments[101].orEmpty().count { "**새로운 지시를 추가했습니다**" in it }, "${repository.comments[101]}")

        val other: String = "$goals/${call(post(goals, """{"instruction":"fake-claude.txt의 이름을 정한다\nfake-claude: goal-asks"}""", "Idempotency-Key" to "two"), 201)["id"].asString()}"
        val issue: Int = waitFor(other) { !it["issueUrl"].isNull }["issueUrl"].asString().substringAfterLast('/').toInt()
        repository.comment(issue, "/ade 중지")
        waitFor(other) { it["status"].asString() == "STOPPED" }
    }

    @Test
    @DisplayName("병합 전 리뷰가 고칠 것을 적으면 코드를 쓴 에이전트가 같은 PR에서 고치고, CI와 리뷰를 다시 받아 병합한다. 고치는 중에 껐다 켜도 한 번만 고치고 사람을 부르지 않는다")
    fun fixesFindings() {
        val goal: String = "$goals/${call(post(goals, """{"instruction":"fake-claude.txt에 두 줄을 더한다\nfake-claude: goal-returned"}""", "Idempotency-Key" to "one"), 201)["id"].asString()}"
        waitUntil("지적한 것을 고치지 않았다") { "RUNNING" in query("select t.status from task t join task_fix f on f.task_id = t.id and f.fix_number = t.fix_number where f.kind = 'FINDINGS'") }
        restart()
        val done: JsonNode = waitFor(goal) { it["status"].asString() !in setOf("ACTIVE") }

        assertEquals("DONE", done["status"].asString(), "$done")
        assertEquals("2 2 0 0", done["results"].let { results -> listOf("merged", "mergedByServer", "answers", "requests").joinToString(" ") { results[it].asString() } })
        assertEquals(listOf("바르게 고쳤다", "바르게 고쳤다"), git.run(gitHub.folderOf("octo/first"), "show", "main:fake-claude.txt").trim().lines())
        assertEquals(2, repository.pullRequests.size)
        assertEquals(listOf("RETURNED PUSHED APPROVED", "RETURNED PUSHED APPROVED"), query("select group_concat(result order by fix_number separator ' ') from task_fix group by task_id"))
        waitUntil("병합한 것을 알리지 않았다") { (1..2).all { "이전 리뷰의 지적 사항은 수정한 뒤 다시 리뷰했습니다." in repository.comments[it].orEmpty().joinToString() } }
        // 넘기거나 고쳤다고 알리지 않는다.
        assertEquals(listOf(1, 1), (1..2).map { repository.comments[it].orEmpty().size })
    }

    @Test
    @DisplayName("사람이 쓴 이슈에 /ade 목표라고 쓰면 그 이슈에서 시작해 나누고 병합하고, 결과를 적고 닫는다. 화면을 쓰지 않는다. 멈춘 것은 이슈를 열어 두고 고쳐서 다시 시작한다")
    fun startsFromIssue() {
        repository.issues[5] = "fake-claude.txt에 두 줄을 더한다\nfake-claude: goal"
        repository.comment(5, "/ade 목표")
        waitUntil("시작하지 않았다") { repository.comments[5].orEmpty().any { "이 이슈를 목표로 접수했습니다" in it && "자동 병합 규칙을 충족한 PR은 ADE가 병합하고" in it } }
        restart()
        waitUntil("끝난 것을 알리지 않았다") { repository.comments[5].orEmpty().any { "**목표를 완료했습니다.**" in it && "- 병합한 PR: #1, #2 (ADE가 2개)" in it } }
        waitUntil("끝난 이슈를 닫지 않았다") { repository.closedIssues == setOf(5, 101, 102) }
        assertEquals(setOf(101, 102), repository.createdIssues.toSet())
        assertEquals(emptyList<Int>(), repository.notPlannedIssues.toList())
        assertTrue("목표: #5" in repository.issues.getValue(101), repository.issues.getValue(101))
        val goal: String = "$goals/${get(goals).values().single()["id"].asString()}"
        assertTrue(get(goal)["issueUrl"].asString().endsWith("/issues/5"), "${get(goal)}")

        repository.issues[6] = "fake-claude.txt의 이름을 정한다\nfake-claude: goal-asks"
        repository.comment(6, "/ade 목표")
        waitUntil("묻지 않았다") { repository.comments[6].orEmpty().any { "파일의 이름을 무엇으로 할까" in it } }
        repository.comment(6, "/ade 중지")
        waitUntil("멈추지 않았다") { repository.comments[6].orEmpty().any { "이 이슈는 닫지 않습니다" in it } }
        repository.comment(6, "/ade 목표")
        waitUntil("다시 시작하지 않았다") { repository.comments[6].orEmpty().count { "이 이슈를 목표로 접수했습니다" in it } == 2 }
        assertTrue(6 !in repository.closedIssues)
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
    private fun post(path: String, body: String, vararg headers: Pair<String, String>): HttpRequest.Builder {
        val csrf: JsonNode = get("/api/v1/session")["csrf"]
        val request: HttpRequest.Builder = request(path).header("Content-Type", "application/json").header(csrf["headerName"].asString(), csrf["token"].asString()).POST(HttpRequest.BodyPublishers.ofString(body))
        headers.forEach { (name, value) -> request.header(name, value) }
        return request
    }

    private fun call(request: HttpRequest.Builder, status: Int): JsonNode {
        val response: HttpResponse<String> = browser.send(request.build(), HttpResponse.BodyHandlers.ofString())
        assertEquals(status, response.statusCode()) { "${response.uri().path}\n${response.body()}" }
        return json.readTree(response.body())
    }

    // Goal의 상태가 조건에 맞을 때까지 읽는다.
    private fun waitFor(path: String, condition: (JsonNode) -> Boolean): JsonNode {
        var last: JsonNode = get(path)
        val deadline: Instant = Instant.now().plus(LIMIT)
        while (!condition(last)) {
            assertTrue(Instant.now().isBefore(deadline)) { last.toPrettyString() }
            Thread.sleep(100)
            last = get(path)
        }
        return last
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
        private const val LOGIN = "/oauth2/authorization/github"
        private val LIMIT: Duration = Duration.ofSeconds(40)
    }
}
