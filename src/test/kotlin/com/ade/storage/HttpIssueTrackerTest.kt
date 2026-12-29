package com.ade.storage

import com.ade.domain.ClosedIssue
import com.ade.domain.GitHubAppIdentity
import com.ade.domain.GitHubUnavailableException
import com.ade.domain.IssueLabel
import com.ade.domain.IssueTracker
import com.ade.domain.Labeler
import com.ade.domain.OpenIssue
import com.ade.domain.ProjectId
import com.ade.domain.RepositoryRef
import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.security.PrivateKey
import java.util.concurrent.CopyOnWriteArrayList
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.mockito.Mockito.mock
import org.springframework.beans.factory.support.StaticListableBeanFactory

// GitHub 대신 이 컴퓨터에 띄운 HTTP 서버를 호출한다.
class HttpIssueTrackerTest {
    // "GET /issues/1"처럼 저장소의 주소를 뺀 요청마다 상태 코드와 본문. 정하지 않은 요청에는 404로 답한다.
    private val responses: MutableMap<String, Pair<Int, String>> = mutableMapOf()
    private val requests: MutableList<String> = CopyOnWriteArrayList()
    private val bodies: MutableList<String> = CopyOnWriteArrayList()
    private val server: HttpServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)

    // ADE가 만든 이슈의 번호. 프로젝트의 저장소에서만 조회한다.
    private var created: Map<Int, Boolean> = emptyMap()
    private val goals: GoalRepository = mock(GoalRepository::class.java) { created }
    private val tracker: IssueTracker = trackerOf(GitHubAppIdentity(APP_ID, mock(PrivateKey::class.java), slug = "ade"))

    @BeforeEach
    fun start() {
        server.createContext("/") { exchange ->
            val request = "${exchange.requestMethod} ${exchange.requestURI.toString().removePrefix("/repos/octo/sample")}".trim()
            requests += request
            exchange.requestBody.readAllBytes().decodeToString().takeIf { it.isNotEmpty() }?.let { bodies += it }
            val (status: Int, body: String) = responses[request] ?: (404 to """{"message":"Not Found"}""")
            exchange.responseHeaders.add("Content-Type", "application/json; charset=utf-8")
            exchange.sendResponseHeaders(status, body.toByteArray().size.toLong())
            exchange.responseBody.use { it.write(body.toByteArray()) }
        }
        server.start()
    }

    @AfterEach
    fun stop() = server.stop(0)

    @Test
    @DisplayName("열린 이슈를 PR을 빼고 읽는다. 라벨은 문자열과 객체를 모두 읽고, 지워진 계정은 ghost로 나온다")
    fun findsOpen() {
        responses[openPage(1)] = 200 to (101..200).reversed().joinToString(",", "[", "]") { issue(it, extra = if (it % 2 == 0) ""","pull_request":{"url":"x"}""" else "") }
        // 101번은 읽는 사이에 다음 쪽으로 밀려 다시 나온다.
        responses[openPage(2)] = 200 to "[${issue(101)},${issue(7, labels = """["bug",{"name":"Tier:T1"},{"name":null}]""", assignees = """[{"login":"kim","id":2}]""")},${issue(6, user = "null", association = "NONE")}]"

        val found: List<OpenIssue> = tracker.findOpen(SAMPLE)

        assertEquals((101..199 step 2).reversed() + listOf(7, 6), found.map { it.number })
        val issue: OpenIssue = found.single { it.number == 7 }
        assertEquals("제목 7 octo 1 true [bug, Tier:T1] [kim] 2026-12-24T00:00:00Z", with(issue) { "$title ${author.login} ${author.id} ${author.trusted} $labels $assignees $createdAt" })
        assertTrue(issue.has(IssueLabel.T1))
        assertEquals("ghost null false [] []", with(found.last()) { "${author.login} ${author.id} ${author.trusted} $labels $assignees" })
    }

    @Test
    @DisplayName("열린 이슈와 PR은 500개까지만 읽는다")
    fun limitsOpen() {
        (1..6).forEach { page -> responses[openPage(page)] = 200 to (1..100).joinToString(",", "[", "]") { issue(page * 1000 + it) } }

        assertEquals(500, tracker.findOpen(SAMPLE).size)
        assertEquals((1..5).map(::openPage), requests)
    }

    @Test
    @DisplayName("ADE가 만든 이슈는 신뢰한다. 사람이 App을 통해 등록한 이슈는 App이 등록한 것으로 보지 않는다")
    fun tellsAuthors() {
        created = mapOf(1 to true, 2 to false)
        val app = ""","performed_via_github_app":{"id":$APP_ID,"slug":"ade"}"""
        val bot = """{"login":"ade[bot]","id":9,"type":"Bot"}"""
        responses[openPage(1)] = 200 to "[${listOf(1, 2, 3).joinToString(",") { issue(it, user = bot, association = "NONE", extra = app) }},${issue(4, extra = app)},${issue(5)}]"

        fun describe(repository: RepositoryRef): List<String> = tracker.findOpen(repository).map { "${it.number} ${it.author.trusted} ${it.appId}" }

        assertEquals(listOf("1 true $APP_ID", "2 true $APP_ID", "3 false $APP_ID", "4 true null", "5 true null"), describe(RepositoryRef("octo/sample", ProjectId("prj_1"))))
        // 프로젝트가 아니면 ADE가 만든 이슈가 없다.
        assertEquals("1 false $APP_ID", describe(SAMPLE).first())
    }

    @Test
    @DisplayName("최근에 닫힌 이슈를 30개까지 읽고, 하지 않기로 한 것을 구분한다")
    fun findsRecentlyClosed() {
        val reasons: List<String> = listOf("\"completed\"", "\"not_planned\"", "\"duplicate\"", "null")
        val closed: List<String> = reasons.mapIndexed { index, reason -> issue(index + 1, extra = ""","state_reason":$reason""") }
        responses["GET /issues?state=closed&sort=updated&direction=desc&per_page=100&page=1"] = 200 to
            (listOf(issue(99, extra = ""","pull_request":{"url":"x"}""")) + closed + (100..150).map { issue(it) }).joinToString(",", "[", "]")

        val found: List<ClosedIssue> = tracker.findRecentlyClosed(SAMPLE)

        assertEquals(30, found.size)
        assertEquals(listOf("1 false", "2 true", "3 true", "4 false"), found.take(4).map { "${it.number} ${it.isDropped}" })
        assertEquals("제목 1", found.first().title)
    }

    @Test
    @DisplayName("이슈 하나를 읽는다. 닫혔거나 PR이거나 없으면 null이다")
    fun findsOne() {
        responses["GET /issues/1"] = 200 to issue(1, labels = """["bug"]""")
        responses["GET /issues/2"] = 200 to issue(2, state = "closed")
        responses["GET /issues/3"] = 200 to issue(3, extra = ""","pull_request":{"url":"x"}""")
        responses["GET /issues/4"] = 410 to "{}"

        assertEquals(setOf("bug"), tracker.find(SAMPLE, 1)?.labels)
        assertEquals(listOf(null, null, null, null), (2..5).map { tracker.find(SAMPLE, it) })
    }

    @Test
    @DisplayName("README를 읽는다. 없으면 null이다")
    fun findsReadme() {
        assertNull(tracker.findReadme(SAMPLE))

        responses["GET /readme"] = 200 to "# 샘플\n설명"
        assertEquals("# 샘플\n설명", tracker.findReadme(SAMPLE))
    }

    @Test
    @DisplayName("저장소에 없는 라벨은 색과 설명을 정해 만든 뒤 붙인다. 한 번 확인한 라벨은 다시 확인하지 않는다")
    fun addsLabels() {
        responses["GET /labels/bug"] = 200 to "{}"
        responses["POST /labels"] = 201 to "{}"
        responses["POST /issues/3/labels"] = 200 to "[]"

        repeat(2) { tracker.addLabels(SAMPLE, 3, linkedSetOf(IssueLabel.BUG, IssueLabel.T1)) }

        assertEquals(listOf("GET /labels/bug", "GET /labels/tier%3AT1", "POST /labels", "POST /issues/3/labels", "POST /issues/3/labels"), requests)
        assertEquals("""{"name":"tier:T1","color":"c2e0c6","description":"설계 변경 없는 수정"}""", bodies.first())
        assertEquals("""{"labels":["bug","tier:T1"]}""", bodies.last())

        tracker.addLabels(SAMPLE, 3, emptySet())
        assertEquals(5, requests.size)
    }

    @Test
    @DisplayName("라벨을 다른 곳에서 먼저 만들었으면 그대로 붙인다. 만들지 못했으면 붙이지 않는다")
    fun createsLabelOnce() {
        responses["POST /issues/3/labels"] = 200 to "[]"
        responses["POST /labels"] = 422 to """{"message":"Validation Failed","errors":[{"resource":"Label","code":"invalid","field":"color"}]}"""
        assertThrows(IllegalStateException::class.java) { tracker.addLabels(SAMPLE, 3, setOf(IssueLabel.ADE)) }
        // 저장소를 볼 수 없거나 쓸 권한이 없다.
        listOf(403, 404).forEach { status ->
            responses["POST /labels"] = status to "{}"
            assertThrows(IllegalStateException::class.java) { tracker.addLabels(SAMPLE, 3, setOf(IssueLabel.ADE)) }
        }
        assertFalse("POST /issues/3/labels" in requests)

        responses["POST /labels"] = 422 to """{"message":"Validation Failed","errors":[{"resource":"Label","code":"already_exists","field":"name"}]}"""
        tracker.addLabels(SAMPLE, 3, setOf(IssueLabel.ADE))
        assertEquals("POST /issues/3/labels", requests.last())
    }

    @Test
    @DisplayName("이슈가 없어졌으면 라벨을 붙이지 않고 넘어간다. 저장소를 볼 수 없거나 권한이 없으면 예외다")
    fun skipsMissingIssue() {
        responses["GET /labels/ade"] = 200 to "{}"
        responses["GET"] = 200 to "{}"
        listOf(301, 404, 410).forEach { status ->
            responses["POST /issues/3/labels"] = status to "{}"
            tracker.addLabels(SAMPLE, 3, setOf(IssueLabel.ADE))
        }

        responses["GET"] = 404 to "{}"
        assertThrows(IllegalStateException::class.java) { tracker.addLabels(SAMPLE, 3, setOf(IssueLabel.ADE)) }
        responses["POST /issues/3/labels"] = 403 to "{}"
        assertThrows(IllegalStateException::class.java) { tracker.addLabels(SAMPLE, 3, setOf(IssueLabel.ADE)) }
    }

    @Test
    @DisplayName("라벨을 뗀다. 붙어 있지 않거나 이슈가 없어졌으면 넘어간다")
    fun removesLabel() {
        val request = "DELETE /issues/3/labels/tier%3AT1"
        listOf(200, 301, 404, 410).forEach { status ->
            responses[request] = status to "[]"
            tracker.removeLabel(SAMPLE, 3, IssueLabel.T1)
        }
        assertEquals(List(4) { request }, requests)

        responses[request] = 403 to "{}"
        assertThrows(IllegalStateException::class.java) { tracker.removeLabel(SAMPLE, 3, IssueLabel.T1) }
    }

    @Test
    @DisplayName("라벨을 마지막으로 붙인 사람을 찾는다. 이미 뗐거나 기록이 없으면 null이다")
    fun findsLabeler() {
        val person = """{"login":"octo","id":1,"type":"User"}"""
        // 앞의 100개에는 다른 이벤트와, 먼저 붙였다 뗀 기록이 있다.
        responses[eventPage(1)] = 200 to (List(98) { event("closed", person, label = null) } + event("labeled", """{"login":"kim"}""") + event("unlabeled", person)).joinToString(",", "[", "]")
        responses[eventPage(2)] = 200 to "[${event("labeled", person, label = "ADE", at = "2026-12-25T00:00:00Z")},${event("unlabeled", person, label = "bug")}]"
        assertEquals("octo false 2026-12-25T00:00:00Z", describeLabeler())

        assertNull(findLabeler(event("labeled", person), event("unlabeled", person)))
        assertNull(findLabeler(event("labeled", person, label = "bug")))
        assertNull(findLabeler(event("labeled", person), event("labeled", "null")))
        listOf(301, 404, 410).forEach { status ->
            responses[eventPage(1)] = status to "{}"
            assertNull(tracker.findLabeler(SAMPLE, 3, IssueLabel.ADE))
        }
    }

    @Test
    @DisplayName("ADE의 App이 붙인 라벨을 구분한다. 확실하지 않으면 ADE가 아닌 것으로 본다")
    fun tellsServerLabels() {
        fun isServer(actor: String, app: String = "null", from: IssueTracker = tracker): Boolean? = findLabeler(event("labeled", actor, app = app), from = from)?.isServer
        val bot = """{"login":"ade[bot]","type":"Bot"}"""
        val own = """{"id":$APP_ID}"""

        assertEquals(true, isServer(bot, own))
        // App의 이름이 바뀌어도 id로 안다.
        assertEquals(true, isServer("""{"login":"renamed[bot]","type":"Bot"}""", own))
        assertEquals(true, isServer(bot))
        assertEquals(false, isServer("""{"login":"other[bot]","type":"Bot"}"""))
        assertEquals(false, isServer(bot, """{"id":1}"""))
        // 사람이 App을 통해 붙인 것은 사람이 한 일이다.
        assertEquals(false, isServer("""{"login":"octo","type":"User"}""", own))

        assertEquals(false, isServer(bot, own, from = trackerOf(null)))
        assertEquals(false, isServer(bot, from = trackerOf(GitHubAppIdentity(APP_ID, mock(PrivateKey::class.java)))))
    }

    @Test
    @DisplayName("이벤트가 너무 많아 끝까지 읽지 못하면 라벨을 붙인 사람을 모르는 것으로 한다")
    fun stopsReadingEvents() {
        val page: String = List(100) { event("labeled", """{"login":"octo"}""") }.joinToString(",", "[", "]")
        (1..11).forEach { responses[eventPage(it)] = 200 to page }
        assertNull(tracker.findLabeler(SAMPLE, 3, IssueLabel.ADE))
        assertEquals(10, requests.size)

        responses[eventPage(10)] = 200 to "[]"
        assertEquals("octo", tracker.findLabeler(SAMPLE, 3, IssueLabel.ADE)?.login)
    }

    @Test
    @DisplayName("write와 admin 권한이 있는 사람만 저장소에 쓸 수 있다")
    fun checksPermission() {
        fun canWrite(status: Int, permission: String): Boolean {
            responses["GET /collaborators/octo/permission"] = status to """{"permission":"$permission","role_name":"custom"}"""
            return tracker.canWrite(SAMPLE, "octo")
        }
        assertEquals(listOf(true, true, false, false), listOf("admin", "write", "read", "none").map { canWrite(200, it) })
        assertFalse(canWrite(404, "admin"))
        assertThrows(IllegalStateException::class.java) { canWrite(403, "admin") }

        assertFalse(tracker.canWrite(SAMPLE, "ade[bot]"))
        assertEquals("GET /collaborators/ade%5Bbot%5D/permission", requests.last())
    }

    @Test
    @DisplayName("먼저 끝나야 하는 이슈 가운데 열려 있는 것만 찾는다. 이슈가 없으면 비어 있다")
    fun findsBlockers() {
        val request = "GET /issues/3/dependencies/blocked_by?per_page=100&page=1"
        responses[request] = 200 to """[{"number":1,"state":"open"},{"number":2,"state":"closed"},{"number":9,"state":"open","repository_url":"https://api.github.com/repos/octo/other"}]"""
        assertEquals(listOf(1, 9), tracker.findOpenBlockers(SAMPLE, 3))

        listOf(404, 410).forEach { status ->
            responses[request] = status to "{}"
            assertEquals(emptyList<Int>(), tracker.findOpenBlockers(SAMPLE, 3))
        }
    }

    @Test
    @DisplayName("GitHub에 연결하지 못한 것과 권한이 없는 것을 구분한다")
    fun tellsOutageFromLostAccess() {
        val calls: List<() -> Any?> = listOf(
            { tracker.findOpen(SAMPLE) },
            { tracker.findRecentlyClosed(SAMPLE) },
            { tracker.addLabels(SAMPLE, 3, setOf(IssueLabel.ADE)) },
            { tracker.removeLabel(SAMPLE, 3, IssueLabel.ADE) },
            { tracker.findLabeler(SAMPLE, 3, IssueLabel.ADE) },
            { tracker.canWrite(SAMPLE, "octo") },
            { tracker.findOpenBlockers(SAMPLE, 3) },
        )
        val paths: List<String> = listOf(
            openPage(1), "GET /issues?state=closed&sort=updated&direction=desc&per_page=100&page=1", "GET /labels/ade", "DELETE /issues/3/labels/ade", eventPage(1), "GET /collaborators/octo/permission",
            "GET /issues/3/dependencies/blocked_by?per_page=100&page=1",
        )
        paths.forEach { responses[it] = 502 to "{}" }
        calls.forEach { assertThrows(GitHubUnavailableException::class.java) { it() } }
        paths.forEach { responses[it] = 403 to "{}" }
        calls.forEach { assertThrows(IllegalStateException::class.java) { it() } }
        server.stop(0)
        calls.forEach { assertThrows(GitHubUnavailableException::class.java) { it() } }
    }

    private fun trackerOf(identity: GitHubAppIdentity?): IssueTracker = HttpIssueTracker(
        testGitHubApi("http://127.0.0.1:${server.address.port}"),
        goals,
        StaticListableBeanFactory(if (identity == null) emptyMap() else mapOf("identity" to identity)).getBeanProvider(GitHubAppIdentity::class.java),
    )

    private fun findLabeler(vararg events: String, from: IssueTracker = tracker): Labeler? {
        responses[eventPage(1)] = 200 to events.joinToString(",", "[", "]")
        return from.findLabeler(SAMPLE, 3, IssueLabel.ADE)
    }

    private fun describeLabeler(): String? = tracker.findLabeler(SAMPLE, 3, IssueLabel.ADE)?.let { "${it.login} ${it.isServer} ${it.at}" }

    private fun openPage(page: Int): String = "GET /issues?state=open&sort=created&direction=desc&per_page=100&page=$page"

    private fun eventPage(page: Int): String = "GET /issues/3/events?per_page=100&page=$page"

    private fun event(event: String, actor: String, label: String? = "ade", app: String = "null", at: String = "2026-12-24T00:00:00Z"): String =
        """{"event":"$event","actor":$actor,"created_at":"$at","performed_via_github_app":$app${label?.let { ""","label":{"name":"$it","color":"5319e7"}""" }.orEmpty()}}"""

    private fun issue(
        number: Int,
        user: String = """{"login":"octo","id":1,"type":"User"}""",
        association: String = "OWNER",
        labels: String = "[]",
        assignees: String = "[]",
        state: String = "open",
        extra: String = "",
    ): String = """{"number":$number,"title":"제목 $number","state":"$state","user":$user,"author_association":"$association","labels":$labels,"assignees":$assignees,"created_at":"2026-12-24T00:00:00Z"$extra}"""

    companion object {
        private const val APP_ID = 4242L
    }
}
