package com.ade.storage

import com.ade.domain.GitHubAppIdentity
import com.ade.domain.GitHubCredentialProvider
import com.ade.domain.GitHubEndpoint
import com.ade.domain.GitHubUnavailableException
import com.ade.domain.GitHubAccess
import com.ade.domain.GoalIssues
import com.ade.domain.IssueRefusedException
import com.ade.domain.RepositoryAccessLostException
import com.ade.domain.RepositoryRef
import com.sun.net.httpserver.HttpExchange
import java.security.PrivateKey
import java.time.Instant
import java.util.concurrent.CopyOnWriteArrayList
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.mockito.Mockito.mock
import org.springframework.beans.factory.support.StaticListableBeanFactory

// GitHub 대신 이 컴퓨터에 띄운 가짜를 부른다.
class HttpGoalIssuesTest {
    private val gitHub = FakeGitHub()
    private val requests: MutableList<String> = CopyOnWriteArrayList()
    private val issues: GoalIssues = issuesOver(testGitHubApi(gitHub.url))

    @BeforeEach
    fun start() {
        gitHub.bot = "ade[bot]"
        gitHub.appId = APP_ID
        gitHub.intercept = {
            requests += "${it.requestMethod} ${it.requestURI}"
            true
        }
    }

    @AfterEach
    fun stop() = gitHub.close()

    @Test
    @DisplayName("이슈를 만들고 닫는다. 이미 닫혔거나 없어진 이슈를 닫아도 된다")
    fun createsAndCloses() {
        val number: Int = issues.create(SAMPLE, "제목 \"하나\"", "$MARK\n본문")

        assertEquals("제목 \"하나\"", gitHub.titles[number])
        assertEquals("$MARK\n본문", gitHub.issues[number])
        repeat(2) { issues.close(SAMPLE, number, done = true) }
        assertEquals(setOf(number), gitHub.closedIssues.toSet())
        assertEquals(emptySet<Int>(), gitHub.notPlannedIssues.toSet())
        // 하지 못한 이슈는 끝낸 것으로 닫지 않는다.
        issues.close(SAMPLE, number, done = false)
        assertEquals(setOf(number), gitHub.notPlannedIssues.toSet())
        issues.close(SAMPLE, 999, done = true)
        listOf(301, 410).forEach { status ->
            answer(status)
            issues.close(SAMPLE, number, done = true)
        }
    }

    @Test
    @DisplayName("200이어도 닫혔다는 답이 아니면 닫은 것으로 알지 않는다")
    fun closesOnlyWhenAnswered() {
        val number: Int = issues.create(SAMPLE, "제목", "$MARK\n본문")
        listOf("<html>unicorn</html>", "{}", """{"state":"open"}""").forEach {
            answer(200, it)
            assertThrows(GitHubUnavailableException::class.java, { issues.close(SAMPLE, number, done = true) }, it)
        }
    }

    @Test
    @DisplayName("GitHub가 거절한 것만 거절로 알린다. 만들어졌는지 모르는 것은 모두 닿지 않은 것으로 알린다")
    fun separatesRefusalFromUnknown() {
        listOf(400, 403, 404, 410, 422).forEach { status ->
            answer(status, """{"message":"Issues has been disabled in this repository.","documentation_url":"https://docs.github.com"}""")
            val reason: String = assertThrows(IssueRefusedException::class.java) { issues.create(SAMPLE, "제목", MARK) }.reason
            assertTrue(reason.endsWith("(GitHub의 답: Issues has been disabled in this repository.)"), reason)
        }
        answer(403, "{}")
        assertThrows(IssueRefusedException::class.java) { issues.close(SAMPLE, 1, done = true) }

        fun assertUnknown(status: Int, body: String = "{}", vararg headers: Pair<String, String>) {
            answer(status, body, *headers)
            assertThrows(GitHubUnavailableException::class.java, { issues.create(SAMPLE, "제목", MARK) }, "$status $body")
            assertThrows(GitHubUnavailableException::class.java, { issues.findByMark(SAMPLE, MARK, Instant.now()) }, "$status $body")
        }
        listOf(301, 401, 408, 429, 500, 502, 503).forEach { assertUnknown(it) }
        assertUnknown(403, """{"message":"You have exceeded a secondary rate limit."}""")
        assertUnknown(403, "{}", "Retry-After" to "7")
        // 만들었다고 하는데 번호를 읽을 수 없다.
        assertUnknown(201, "")
        assertUnknown(201, "{")
        assertUnknown(201, "<html>", "Content-Type" to "text/html")
        gitHub.intercept = { it.close(); false }
        assertThrows(GitHubUnavailableException::class.java) { issues.create(SAMPLE, "제목", MARK) }
        gitHub.close()
        assertThrows(GitHubUnavailableException::class.java) { issues.create(SAMPLE, "제목", MARK) }
        assertThrows(GitHubUnavailableException::class.java) { issues.findByMark(SAMPLE, MARK, Instant.now()) }
        assertThrows(GitHubUnavailableException::class.java) { issues.close(SAMPLE, 1, done = true) }
    }

    @Test
    @DisplayName("저장소를 볼 권한을 잃었으면 보내기 전에 거절당한 것이다. 찾을 때는 없다고 하지 않는다. worker를 끈 서버는 닿지 않은 것과 같다")
    fun tellsLostAccess() {
        val lost = object : GitHubCredentialProvider {
            override fun access(repository: RepositoryRef): GitHubAccess = throw RepositoryAccessLostException("볼 수 없다")

            override fun discard(repository: RepositoryRef, token: String): Boolean = false
        }
        val blocked: GoalIssues = issuesOver(GitHubApi(GitHubEndpoint(gitHub.url, gitUrl = ""), lost))
        assertEquals("볼 수 없다", assertThrows(IssueRefusedException::class.java) { blocked.create(SAMPLE, "제목", MARK) }.reason)
        assertThrows(GitHubUnavailableException::class.java) { blocked.findByMark(SAMPLE, MARK, Instant.now()) }
        assertThrows(GitHubUnavailableException::class.java) { issuesOver(null).create(SAMPLE, "제목", MARK) }
        assertEquals(emptyList<String>(), requests)
    }

    @Test
    @DisplayName("닫힌 것까지 모든 쪽에서 본문이 표시로 시작하는 이슈를 찾고, 여럿이면 가장 먼저 만든 것이다")
    fun findsByMark() {
        val since: Instant = Instant.now()
        assertNull(issues.findByMark(SAMPLE, MARK, since))
        repeat(100) { issues.create(SAMPLE, "다른 것", "본문 $MARK") }
        val first: Int = issues.create(SAMPLE, "제목", "$MARK\n본문")
        issues.create(SAMPLE, "제목", "$MARK\n본문")
        issues.close(SAMPLE, first, done = true)
        requests.clear()

        assertEquals(first, issues.findByMark(SAMPLE, MARK, since))
        val from: String = requests.first().substringAfter("since=").substringBefore("&")
        assertTrue(Instant.parse(from) in since.minusSeconds(601)..since.minusSeconds(600), from)
        assertEquals((1..2).map { "GET /repos/octo/sample/issues?state=all&since=$from&sort=created&direction=asc&per_page=100&page=$it" }, requests)

        // 둘째 쪽을 읽지 못하면 없다고 하지 않는다.
        gitHub.intercept = { exchange -> !exchange.requestURI.query.endsWith("page=2").also { if (it) exchange.close() } }
        assertThrows(GitHubUnavailableException::class.java) { issues.findByMark(SAMPLE, MARK, since) }
    }

    @Test
    @DisplayName("같은 표시라도 사람이나 다른 App이 썼거나, 그전에 만든 이슈의 본문을 고친 것이거나, PR이면 서버의 것이 아니다")
    fun ignoresForgedMark() {
        val since: Instant = Instant.now()
        fun found(user: String = """{"type":"Bot"}""", app: String? = """{"id":$APP_ID}""", createdAt: Instant = since, extra: String = ""): Int? {
            answer(200, """[{"number":7,"body":"$MARK\n본문","user":$user,"performed_via_github_app":$app,"created_at":"$createdAt"$extra}]""".replace("\n", "\\n"))
            return issues.findByMark(SAMPLE, MARK, since)
        }

        assertEquals(7, found())
        assertEquals(7, found(app = null))
        assertNull(found(user = """{"type":"User"}"""))
        // 다른 App으로 쓴 사람이거나 다른 App이다.
        assertNull(found(user = """{"type":"User"}""", app = null))
        assertNull(found(app = """{"id":1}"""))
        assertNull(found(user = "null"))
        assertNull(found(createdAt = since.minusSeconds(700)))
        assertNull(found(extra = ""","pull_request":{"url":"x"}"""))
    }

    private fun answer(status: Int, body: String = "{}", vararg headers: Pair<String, String>) {
        gitHub.intercept = { exchange: HttpExchange ->
            exchange.responseHeaders.add("Content-Type", "application/json")
            headers.forEach { (name, value) -> exchange.responseHeaders.set(name, value) }
            val bytes: ByteArray = body.toByteArray()
            exchange.sendResponseHeaders(status, if (bytes.isEmpty()) -1 else bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
            false
        }
    }

    private fun issuesOver(api: GitHubApi?): GoalIssues =
        HttpGoalIssues(StaticListableBeanFactory(if (api == null) emptyMap() else mapOf("gitHubApi" to api)).getBeanProvider(GitHubApi::class.java), GitHubAppIdentity(APP_ID, "ade", mock(PrivateKey::class.java)))

    companion object {
        private const val APP_ID = 4242L
        private const val MARK = "<!-- ade:gis_0123456789abcdef0123456789abcdef -->"
    }
}
