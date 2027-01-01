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
import java.time.Instant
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

    // 요청마다 돌려줄 Link header.
    private val links: MutableMap<String, String> = mutableMapOf()
    private val bodies: MutableList<String> = CopyOnWriteArrayList()
    private val server: HttpServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)

    // ADE가 만든 이슈의 번호. 프로젝트의 저장소에서만 조회한다.
    private var created: Map<Int, Boolean> = emptyMap()
    private var filed: Set<Int> = emptySet()
    private val goals: GoalRepository = mock(GoalRepository::class.java) { created }
    private val filedIssues: FiledIssueRepository = mock(FiledIssueRepository::class.java) { filed }
    private val tracker: IssueTracker = trackerOf(GitHubAppIdentity(APP_ID, mock(PrivateKey::class.java), slug = "ade"))

    @BeforeEach
    fun start() {
        server.createContext("/") { exchange ->
            val request = "${exchange.requestMethod} ${exchange.requestURI.toString().removePrefix("/repos/octo/sample")}".trim()
            requests += request
            exchange.requestBody.readAllBytes().decodeToString().takeIf { it.isNotEmpty() }?.let { bodies += it }
            val (status: Int, body: String) = responses[request] ?: (404 to """{"message":"Not Found"}""")
            exchange.responseHeaders.add("Content-Type", "application/json; charset=utf-8")
            links[request]?.let { exchange.responseHeaders.add("Link", it) }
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
        assertEquals("제목 7 octo 1 true [bug, Tier:T1] [kim] 2026-12-24T00:00:00Z 2026-12-25T00:00:00Z", with(issue) { "$title ${author.login} ${author.id} ${author.trusted} $labels $assignees $createdAt $updatedAt" })
        assertTrue(issue.has(IssueLabel.T1))
        assertEquals("ghost null false [] []", with(found.last()) { "${author.login} ${author.id} ${author.trusted} $labels $assignees" })
    }

    @Test
    @DisplayName("참고 목록에 쓰는 열린 이슈와 PR은 500개까지만 읽는다")
    fun limitsOpen() {
        (1..6).forEach { page -> responses[openPage(page)] = 200 to (1..100).joinToString(",", "[", "]") { issue(page * 1000 + it) } }

        assertEquals(500, tracker.findOpen(SAMPLE).size)
        assertEquals((1..5).map(::openPage), requests)
    }

    @Test
    @DisplayName("기준 시각 이후에 등록한 이슈는 500개를 넘어도 모두 읽고, 그보다 앞의 것이 나온 쪽에서 그만둔다")
    fun findsOpenSince() {
        val since: Instant = Instant.parse("2026-12-24T00:00:00Z")
        fun page(number: Int, old: Boolean = false): String = (1..100).joinToString(",", "[", "]") {
            val issue: String = issue(number * 1000 + it, extra = if (it % 2 == 0) PULL_REQUEST else "")
            if (old && it == 100) issue(number * 1000 + it).replace("2026-12-24T00:00:00Z", "2026-12-23T00:00:00Z") else issue
        }
        (1..6).forEach { responses[openPage(it)] = 200 to page(it) }
        responses[openPage(7)] = 200 to page(7, old = true)
        responses[openPage(8)] = 200 to page(8)

        assertTrue(6099 in tracker.findOpenSince(SAMPLE, since).map { it.number })
        assertEquals((1..7).map(::openPage), requests)

        // 기준 시각 이후의 것이 없어도 참고 목록의 범위는 읽는다.
        requests.clear()
        tracker.findOpenSince(SAMPLE, since.plusSeconds(1))
        assertEquals((1..5).map(::openPage), requests)

        // 마지막 쪽에서 끝난다.
        requests.clear()
        responses[openPage(7)] = 200 to "[${issue(7001)}]"
        assertTrue(7001 in tracker.findOpenSince(SAMPLE, since).map { it.number })
        assertEquals((1..7).map(::openPage), requests)
    }

    @Test
    @DisplayName("라벨이 붙은 열린 이슈는 PR이 섞여 500개를 넘어도 마지막 쪽까지 읽는다")
    fun findsAllLabeled() {
        (1..5).forEach { page -> responses[labeledPage(page)] = 200 to (1..100).joinToString(",", "[", "]") { issue((page - 1) * 100 + it, extra = if (it % 2 == 0) PULL_REQUEST else "") } }
        // 499번 이슈가 다음 쪽에도 나온다. 500번은 PR이다.
        responses[labeledPage(6)] = 200 to "[${issue(499)},${issue(501)}]"

        assertEquals((1..499 step 2) + listOf(501), tracker.findOpen(SAMPLE, IssueLabel.ADE).map { it.number })
        assertEquals((1..6).map(::labeledPage), requests)
    }

    @Test
    @DisplayName("중간 쪽을 읽지 못하면 일부만 돌려주지 않고 예외다. 다시 읽으면 모두 읽는다")
    fun failsWithoutPartialList() {
        responses[labeledPage(1)] = 200 to (1..100).joinToString(",", "[", "]") { issue(it) }
        responses[labeledPage(2)] = 502 to "{}"
        assertThrows(GitHubUnavailableException::class.java) { tracker.findOpen(SAMPLE, IssueLabel.ADE) }

        responses[labeledPage(2)] = 200 to "[${issue(101)}]"
        assertEquals((1..101).toList(), tracker.findOpen(SAMPLE, IssueLabel.ADE).map { it.number })
    }

    @Test
    @DisplayName("ADE가 만든 이슈는 신뢰한다. 사람이 App을 통해 등록한 이슈는 App이 등록한 것으로 보지 않는다")
    fun tellsAuthors() {
        created = mapOf(1 to true)
        filed = setOf(2)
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
    @DisplayName("이슈 하나를 읽는다. 닫혔거나 PR이거나 없으면 null이다. 작성자는 닫힌 이슈에서도 읽는다. 저장소의 이름이 바뀌었거나 볼 권한을 잃었으면 null이 아니라 예외다")
    fun findsOne() {
        responses["GET /issues/1"] = 200 to issue(1, labels = """["bug"]""")
        responses["GET /issues/2"] = 200 to issue(2, state = "closed")
        responses["GET /issues/3"] = 200 to issue(3, extra = ""","pull_request":{"url":"x"}""")
        responses["GET /issues/4"] = 410 to "{}"
        responses["GET"] = 200 to "{}"

        assertEquals(setOf("bug"), tracker.find(SAMPLE, 1)?.labels)
        assertEquals(listOf(null, null, null, null), (2..5).map { tracker.find(SAMPLE, it) })
        assertEquals(listOf(true, true, false, false), (1..4).map { tracker.findAuthor(SAMPLE, it) != null })
        listOf(301, 404).forEach { status ->
            responses["GET"] = status to "{}"
            assertThrows(RuntimeException::class.java) { tracker.find(SAMPLE, 5) }
        }
    }

    @Test
    @DisplayName("열린 이슈나 PR의 라벨을 읽는다. 닫혔거나 없으면 null이다")
    fun findsLabels() {
        responses["GET /issues/1"] = 200 to issue(1, labels = """["bug"]""")
        responses["GET /issues/2"] = 200 to issue(2, state = "closed", labels = """["bug"]""")
        responses["GET /issues/3"] = 200 to issue(3, extra = ""","pull_request":{"url":"x"}""")
        responses["GET /issues/4"] = 410 to "{}"
        responses["GET"] = 200 to "{}"

        assertEquals(listOf(setOf("bug"), null, emptySet(), null, null), (1..5).map { tracker.findLabels(SAMPLE, it) })
    }

    @Test
    @DisplayName("라벨이 붙은 열린 이슈와 PR의 번호를 모두 읽는다. 라벨로 거르지 않은 응답을 받아도 라벨이 있는 것만 고른다")
    fun findsLabeled() {
        fun page(number: Int): String = "GET /issues?state=open&labels=needs-human&per_page=100&page=$number"
        val label = """["bug",{"name":"Needs-Human"}]"""
        responses[page(1)] = 200 to (1..100).joinToString(",", "[", "]") { issue(it, labels = if (it == 50) """["bug"]""" else label, extra = if (it == 3) ""","pull_request":{"url":"x"}""" else "") }
        responses[page(2)] = 200 to "[${issue(101, labels = label)},${issue(102)}]"

        assertEquals((1..101).toSet() - 50, tracker.findLabeled(SAMPLE, IssueLabel.NEEDS_HUMAN))
    }

    @Test
    @DisplayName("라벨을 마지막으로 붙이거나 뗀 계정을 id, bot인지, ADE의 App인지와 함께 읽는다")
    fun findsLabelChange() {
        fun describe(vararg events: String): String? {
            responses[eventPage(1)] = 200 to events.joinToString(",", "[", "]")
            return tracker.findLabelChange(SAMPLE, 3, IssueLabel.ADE)?.let { "${it.isAttached} ${it.login} ${it.userId} ${it.isServer} ${it.isBot} ${it.at}" }
        }
        val person = """{"login":"octo","id":1,"type":"User"}"""
        val attached: String = event("labeled", """{"login":"ade[bot]","id":9,"type":"Bot"}""", app = """{"id":$APP_ID}""")

        assertEquals("true ade[bot] 9 true true 2026-12-24T00:00:00Z", describe(attached))
        assertEquals("false octo 1 false false 2026-12-25T00:00:00Z", describe(attached, event("unlabeled", person, at = "2026-12-25T00:00:00Z"), event("unlabeled", person, label = "bug")))
        assertEquals("false stale[bot] 8 false true 2026-12-24T00:00:00Z", describe(attached, event("unlabeled", """{"login":"stale[bot]","id":8,"type":"Bot"}""")))
        assertEquals("false ghost null false false 2026-12-24T00:00:00Z", describe(attached, event("unlabeled", "null")))
        assertNull(describe(event("closed", person, label = null)))
    }

    @Test
    @DisplayName("README를 읽는다. 없으면 null이다")
    fun findsReadme() {
        assertNull(tracker.findReadme(SAMPLE))

        responses["GET /readme"] = 200 to "# 샘플\n설명"
        assertEquals("# 샘플\n설명", tracker.findReadme(SAMPLE))
    }

    @Test
    @DisplayName("INTENT.md를 읽는다. 없거나 비어 있으면 null이다. 저장소를 볼 수 없거나 읽지 못하면 없는 것으로 보지 않고 예외다")
    fun findsIntent() {
        responses["GET"] = 200 to "{}"
        assertNull(tracker.findIntent(SAMPLE))
        responses["GET /contents/INTENT.md"] = 200 to " \n"
        assertNull(tracker.findIntent(SAMPLE))
        responses["GET /contents/INTENT.md"] = 200 to "# 의도\n설명"
        assertEquals("# 의도\n설명", tracker.findIntent(SAMPLE))

        responses["GET /contents/INTENT.md"] = 500 to "{}"
        assertThrows(RuntimeException::class.java) { tracker.findIntent(SAMPLE) }
        responses["GET /contents/INTENT.md"] = 404 to "{}"
        responses["GET"] = 404 to "{}"
        assertThrows(RuntimeException::class.java) { tracker.findIntent(SAMPLE) }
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
    @DisplayName("라벨을 마지막으로 붙인 사람을 찾는다. 이미 뗐거나 기록이 없으면 null이고, 지워진 계정이면 ghost다")
    fun findsLabeler() {
        val person = """{"login":"octo","id":1,"type":"User"}"""
        // 앞의 100개에는 다른 이벤트와, 먼저 붙였다 뗀 기록이 있다.
        responses[eventPage(1)] = 200 to (List(98) { event("closed", person, label = null) } + event("labeled", """{"login":"kim"}""") + event("unlabeled", person)).joinToString(",", "[", "]")
        responses[eventPage(2)] = 200 to "[${event("labeled", person, label = "ADE", at = "2026-12-25T00:00:00Z")},${event("unlabeled", person, label = "bug")}]"
        links[eventPage(1)] = lastPage(2)
        assertEquals("octo false 2026-12-25T00:00:00Z", describeLabeler())
        links.clear()

        assertNull(findLabeler(event("labeled", person), event("unlabeled", person)))
        assertNull(findLabeler(event("labeled", person, label = "bug")))
        assertEquals("ghost" to false, findLabeler(event("labeled", person), event("labeled", "null"))?.let { it.login to it.isServer })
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
    @DisplayName("이벤트가 많으면 마지막 쪽부터 읽어 나중에 붙인 라벨을 찾는다. 열 쪽을 읽어도 없으면 모르는 것으로 한다")
    fun readsNewestEvents() {
        val page: String = List(100) { event("closed", """{"login":"octo"}""", label = null) }.joinToString(",", "[", "]")
        (1..30).forEach { responses[eventPage(it)] = 200 to page }
        links[eventPage(1)] = lastPage(30)
        assertNull(tracker.findLabeler(SAMPLE, 3, IssueLabel.ADE))
        assertEquals(listOf(1) + (21..30).reversed(), requests.map { it.substringAfterLast("=").toInt() })

        responses[eventPage(30)] = 200 to "[${event("unlabeled", """{"login":"octo"}""")},${event("labeled", """{"login":"octo"}""")}]"
        requests.clear()
        assertEquals("octo", tracker.findLabeler(SAMPLE, 3, IssueLabel.ADE)?.login)
        assertEquals(listOf(eventPage(1), eventPage(30)), requests.toList())
        assertTrue(tracker.wasRemoved(SAMPLE, 3, IssueLabel.ADE))
        assertFalse(tracker.wasRemoved(SAMPLE, 3, IssueLabel.BUG))

        links[eventPage(1)] = lastPage(30).substringBefore(", ")
        assertThrows(IllegalStateException::class.java) { tracker.findLabeler(SAMPLE, 3, IssueLabel.ADE) }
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
    @DisplayName("이슈의 담당자로 지정한다. GitHub가 오류 없이 뺀 계정이거나 이슈가 없어졌으면 false고, 권한이 없으면 예외다")
    fun assigns() {
        val request = "POST /issues/3/assignees"
        responses[request] = 201 to """{"assignees":[{"login":"Octo","id":7,"type":"User"}]}"""
        assertTrue(tracker.assign(SAMPLE, 3, "octo"))
        assertEquals(request, requests.last())

        responses[request] = 201 to """{"assignees":[{"login":"other","id":8,"type":"User"}]}"""
        assertFalse(tracker.assign(SAMPLE, 3, "octo"))
        responses[request] = 201 to """{"assignees":[]}"""
        assertFalse(tracker.assign(SAMPLE, 3, "octo"))

        responses["GET"] = 200 to "{}"
        listOf(301, 404, 410).forEach { status ->
            responses[request] = status to "{}"
            assertFalse(tracker.assign(SAMPLE, 3, "octo"))
        }
        // 담당자를 더 지정할 수 없는 이슈다.
        responses[request] = 422 to "{}"
        assertFalse(tracker.assign(SAMPLE, 3, "octo"))
        responses[request] = 403 to "{}"
        assertThrows(IllegalStateException::class.java) { tracker.assign(SAMPLE, 3, "octo") }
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
            { tracker.wasRemoved(SAMPLE, 3, IssueLabel.ADE) },
            { tracker.findOpen(SAMPLE, IssueLabel.ADE) },
            { tracker.canWrite(SAMPLE, "octo") },
            { tracker.findOpenBlockers(SAMPLE, 3) },
            { tracker.findText(SAMPLE, 3) },
            { tracker.findLabels(SAMPLE, 3) },
            { tracker.findLabeled(SAMPLE, IssueLabel.ADE) },
            { tracker.findLabelChange(SAMPLE, 3, IssueLabel.ADE) },
        )
        val paths: List<String> = listOf(
            openPage(1), "GET /issues?state=closed&sort=updated&direction=desc&per_page=100&page=1", "GET /labels/ade", "DELETE /issues/3/labels/ade", eventPage(1), eventPage(1), "GET /issues?state=open&labels=ade&sort=created&direction=asc&per_page=100&page=1", "GET /collaborators/octo/permission",
            "GET /issues/3/dependencies/blocked_by?per_page=100&page=1", "POST /graphql",
            "GET /issues/3", "GET /issues?state=open&labels=ade&per_page=100&page=1", eventPage(1),
        )
        paths.forEach { responses[it] = 502 to "{}" }
        calls.forEach { assertThrows(GitHubUnavailableException::class.java) { it() } }
        paths.forEach { responses[it] = 403 to "{}" }
        calls.forEach { assertThrows(IllegalStateException::class.java) { it() } }
        server.stop(0)
        calls.forEach { assertThrows(GitHubUnavailableException::class.java) { it() } }
    }

    @Test
    @DisplayName("이슈의 제목과 본문을 고친 때와 함께 읽는다. 본문을 고친 때와 제목을 바꾼 때 가운데 나중 것이고, 고치지 않았으면 없다")
    fun findsText() {
        fun describe(edited: String, renamed: String): String {
            responses["POST /graphql"] = 200 to """{"data":{"repository":{"issue":{"title":"제목","bodyText":"본문","lastEditedAt":$edited,"renames":{"nodes":[$renamed]}}}}}"""
            return checkNotNull(tracker.findText(SAMPLE, 7)).let { "${it.title} ${it.body} ${it.editedAt}" }
        }

        assertEquals("제목 본문 null", describe("null", ""))
        assertEquals("제목 본문 2026-12-24T01:00:00Z", describe("\"2026-12-24T01:00:00Z\"", ""))
        assertEquals("제목 본문 2026-12-24T02:00:00Z", describe("null", """{"createdAt":"2026-12-24T02:00:00Z"}"""))
        assertEquals("제목 본문 2026-12-24T02:00:00Z", describe("\"2026-12-24T01:00:00Z\"", """{"createdAt":"2026-12-24T02:00:00Z"}"""))
        assertEquals("제목 본문 2026-12-24T03:00:00Z", describe("\"2026-12-24T03:00:00Z\"", """{"createdAt":"2026-12-24T02:00:00Z"}"""))
        assertTrue(bodies.all { """"variables":{"owner":"octo","name":"sample","number":7}""" in it && "RENAMED_TITLE_EVENT" in it }, bodies.toString())
    }

    @Test
    @DisplayName("본문은 원문이 아니라 GitHub가 화면에 보이는 글만 뽑은 것(bodyText)을 읽는다. 표에서 생긴 빈 줄은 줄이고 들여쓰기는 그대로 둔다")
    fun readsShownText() {
        responses["POST /graphql"] = 200 to """{"data":{"repository":{"issue":{"title":"제목","bodyText":"표\n\n\n  \n\n칸\n\n    if (a < b)\n        c()","lastEditedAt":null,"renames":{"nodes":[]}}}}}"""
        assertEquals("표\n\n칸\n\n    if (a < b)\n        c()", tracker.findText(SAMPLE, 7)?.body)
        assertTrue("bodyText" in bodies.single() && "body\\n" !in bodies.single(), bodies.single())
    }

    @Test
    @DisplayName("이슈가 없으면 본문도 없다. GraphQL은 실패해도 상태 코드가 200이라, 호출 한도와 권한 오류를 본문으로 구분한다")
    fun distinguishesTextFailures() {
        fun answer(data: String, type: String) {
            responses["POST /graphql"] = 200 to """{"data":$data,"errors":[{"type":"$type","path":["repository"],"message":"거절한 이유"}]}"""
        }

        answer("""{"repository":{"issue":null}}""", "NOT_FOUND")
        assertNull(tracker.findText(SAMPLE, 7))
        answer("null", "RATE_LIMITED")
        assertThrows(GitHubUnavailableException::class.java) { tracker.findText(SAMPLE, 7) }
        // 저장소를 볼 수 없는 것은 이슈가 없는 것이 아니다.
        listOf("""{"repository":null}""" to "NOT_FOUND", """{"repository":{"issue":null}}""" to "FORBIDDEN").forEach { (data, type) ->
            answer(data, type)
            assertTrue("거절한 이유" in assertThrows(IllegalStateException::class.java) { tracker.findText(SAMPLE, 7) }.message.orEmpty())
        }
    }

    @Test
    @DisplayName("빈 줄이 아주 많이 이어지는 본문도 읽는다")
    fun readsManyBlankLines() {
        responses["POST /graphql"] = 200 to """{"data":{"repository":{"issue":{"title":"제목","bodyText":"앞${"\\n \\n".repeat(20_000)}뒤","lastEditedAt":null,"renames":{"nodes":[]}}}}}"""
        assertEquals("앞\n\n뒤", tracker.findText(SAMPLE, 7)?.body)
    }

    private fun trackerOf(identity: GitHubAppIdentity?): IssueTracker = HttpIssueTracker(
        testGitHubApi("http://127.0.0.1:${server.address.port}"),
        goals,
        filedIssues,
        StaticListableBeanFactory(if (identity == null) emptyMap() else mapOf("identity" to identity)).getBeanProvider(GitHubAppIdentity::class.java),
    )

    private fun findLabeler(vararg events: String, from: IssueTracker = tracker): Labeler? {
        responses[eventPage(1)] = 200 to events.joinToString(",", "[", "]")
        return from.findLabeler(SAMPLE, 3, IssueLabel.ADE)
    }

    private fun describeLabeler(): String? = tracker.findLabeler(SAMPLE, 3, IssueLabel.ADE)?.let { "${it.login} ${it.isServer} ${it.at}" }

    private fun openPage(page: Int): String = "GET /issues?state=open&sort=created&direction=desc&per_page=100&page=$page"

    private fun labeledPage(page: Int): String = "GET /issues?state=open&labels=ade&sort=created&direction=asc&per_page=100&page=$page"

    private fun lastPage(page: Int): String = """<https://api.github.com/repositories/1/issues/3/events?per_page=100&page=2>; rel="next", <https://api.github.com/repositories/1/issues/3/events?per_page=100&page=$page>; rel="last""""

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
    ): String = """{"number":$number,"title":"제목 $number","state":"$state","user":$user,"author_association":"$association","labels":$labels,"assignees":$assignees,"created_at":"2026-12-24T00:00:00Z","updated_at":"2026-12-25T00:00:00Z"$extra}"""

    companion object {
        private const val APP_ID = 4242L
        private const val PULL_REQUEST = ""","pull_request":{"url":"x"}"""
    }
}
