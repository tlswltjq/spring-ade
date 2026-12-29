package com.ade.storage

import com.ade.domain.GitHubUnavailableException
import com.ade.domain.IssueList
import com.ade.domain.IssuePage
import com.ade.domain.ListedIssue
import com.ade.domain.ProjectId
import com.ade.domain.RepositoryRef
import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.time.Duration
import java.time.Instant
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.mockito.Mockito.mock
import org.springframework.beans.factory.support.StaticListableBeanFactory

// GitHub 대신 이 컴퓨터에 띄운 HTTP 서버를 부른다.
class HttpIssueListTest {
    private val responses: MutableMap<String, Pair<Int, String>> = mutableMapOf()
    private var headers: Map<String, String> = emptyMap()
    private val requests: MutableList<String> = mutableListOf()
    private val server: HttpServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)

    // 서버가 만든 이슈의 번호와 Goal 자신의 이슈인지. 프로젝트의 저장소에서만 묻는다. DB의 것은 ProjectWorkTest가 본다.
    private var created: Map<Int, Boolean> = emptyMap()
    private val goals: GoalRepository = mock(GoalRepository::class.java) { created }

    // 화면이나 작업에서 등록한 이슈의 번호.
    private var filed: Set<Int> = emptySet()
    private val filedIssues: FiledIssueRepository = mock(FiledIssueRepository::class.java) { filed }

    private val list: IssueList = listOver(mapOf("gitHubApi" to testGitHubApi("http://127.0.0.1:${server.address.port}")))

    @BeforeEach
    fun start() {
        server.createContext("/") { exchange ->
            requests += exchange.requestURI.toString()
            val (status: Int, body: String) = responses[exchange.requestURI.toString()] ?: (404 to "{}")
            exchange.responseHeaders.add("Content-Type", "application/json; charset=utf-8")
            headers.forEach { (name, value) -> exchange.responseHeaders.set(name, value) }
            exchange.sendResponseHeaders(status, body.toByteArray().size.toLong())
            exchange.responseBody.use { it.write(body.toByteArray()) }
        }
        server.start()
    }

    @AfterEach
    fun stop() = server.stop(0)

    @Test
    @DisplayName("PR을 빼고 한 쪽을 채운다. GitHub의 한 쪽이 모두 PR이어도 다음 쪽까지 읽는다")
    fun skipsPullRequests() {
        page(1, (1..100).map { issue(it, isPullRequest = true) })
        page(2, (101..200).map { issue(it, isPullRequest = it % 2 == 0) })

        val first: IssuePage = list.findOpen(SAMPLE, 0)
        assertEquals((101..159 step 2).toList(), first.issues.map { it.number })
        assertEquals(true, first.hasNext)
        assertEquals(2, requests.size)
        val issue: ListedIssue = first.issues.first()
        assertEquals("제목 101 octo true true 2026-12-24T00:00:00Z", listOf(issue.title, issue.author.login, issue.author.trusted, issue.isOpen, issue.updatedAt).joinToString(" "))

        // 남은 이슈가 없으면 마지막 쪽이다.
        page(3, emptyList())
        val last: IssuePage = list.findOpen(SAMPLE, 1)
        assertEquals((161..199 step 2).toList(), last.issues.map { it.number })
        assertFalse(last.hasNext)
        assertEquals(emptyList<Int>(), list.findOpen(SAMPLE, Int.MAX_VALUE - 1).issues.map { it.number })
    }

    @Test
    @DisplayName("번호로 찾은 것이 없거나 PR이면 null이다. 닫힌 이슈는 찾는다")
    fun findsByNumber() {
        assertNull(list.find(SAMPLE, 1))
        responses["/repos/octo/sample/issues/2"] = 200 to issue(2, isPullRequest = true)
        assertNull(list.find(SAMPLE, 2))
        responses["/repos/octo/sample/issues/3"] = 200 to issue(3, state = "closed", user = "null")
        assertEquals("ghost false", list.find(SAMPLE, 3)!!.let { "${it.author.login} ${it.isOpen}" })
        responses["/repos/octo/sample/issues/4"] = 410 to "{}"
        assertNull(list.find(SAMPLE, 4))
    }

    @Test
    @DisplayName("서버가 만든 이슈는 글쓴이가 bot이어도 맡길 수 있다. Goal 자신의 이슈는 맡기지 않는다")
    fun trustsCreatedIssues() {
        val project = RepositoryRef("octo/sample", ProjectId("prj_1"))
        created = mapOf(1 to true, 2 to false)
        page(1, (1..3).map { issue(it).replace("OWNER", "NONE") })

        fun describe(repository: RepositoryRef): List<String> = list.findOpen(repository, 0).issues.map { "${it.author.trusted} ${it.isGoal} ${it.isAssignable}" }
        assertEquals(listOf("true true false", "true false true", "false false false"), describe(project))
        assertEquals(List(3) { "false false false" }, describe(SAMPLE))
        responses["/repos/octo/sample/issues/2"] = 200 to issue(2)
        assertEquals(true, list.find(project, 2)?.isAssignable)

        // 화면이나 작업에서 등록한 이슈도 맡길 수 있다.
        filed = setOf(3)
        assertEquals(listOf("true true false", "true false true", "true false true"), describe(project))
        assertEquals(List(3) { "false false false" }, describe(SAMPLE))
    }

    @Test
    @DisplayName("열린 이슈를 끝까지 읽는다. 하지 않기로 하고 닫은 것과 끝내고 닫은 것을 구분한다")
    fun findsAllOpen() {
        page(1, (1..100).map { issue(it, isPullRequest = it == 1) })
        page(2, listOf(issue(101)))
        assertEquals((2..101).toList(), list.findAllOpen(SAMPLE).map { it.number })
        // 끝까지 읽지 못했으면 읽은 것만 돌려주지 않는다.
        responses[url(2)] = 502 to "{}"
        assertThrows(GitHubUnavailableException::class.java) { list.findAllOpen(SAMPLE) }

        fun declined(state: String, reason: String): Boolean {
            responses["/repos/octo/sample/issues/9"] = 200 to issue(9, state = state).replace("\"state\":", "\"state_reason\":$reason,\"state\":")
            return list.find(SAMPLE, 9)!!.isDeclined
        }
        assertEquals(listOf(true, true), listOf("\"not_planned\"", "\"duplicate\"").map { declined("closed", it) })
        assertEquals(listOf(false, false, false), listOf(declined("closed", "\"completed\""), declined("closed", "null"), declined("open", "\"reopened\"")))
    }

    @Test
    @DisplayName("기다리면 풀리는 것과 권한이 없는 것을 구분한다")
    fun distinguishesOutage() {
        responses[url(1)] = 502 to "{}"
        assertThrows(GitHubUnavailableException::class.java) { list.findOpen(SAMPLE, 0) }
        responses[url(1)] = 403 to "{}"
        headers = mapOf("Retry-After" to "7")
        assertEquals(Duration.ofSeconds(7), assertThrows(GitHubUnavailableException::class.java) { list.findOpen(SAMPLE, 0) }.retryAfter)
        headers = emptyMap()
        // 권한이 없거나, 저장소가 이슈를 쓰지 않는다.
        listOf(403, 404, 410).forEach { status ->
            responses[url(1)] = status to "{}"
            assertThrows(IllegalStateException::class.java) { list.findOpen(SAMPLE, 0) }
        }
        assertThrows(GitHubUnavailableException::class.java) { listOver(emptyMap()).findOpen(SAMPLE, 0) }
    }

    private fun listOver(beans: Map<String, Any>): IssueList = HttpIssueList(StaticListableBeanFactory(beans).getBeanProvider(GitHubApi::class.java), goals, filedIssues)

    private fun page(number: Int, issues: List<String>) {
        responses[url(number)] = 200 to issues.joinToString(",", "[", "]")
    }

    private fun url(page: Int): String = "/repos/octo/sample/issues?state=open&per_page=100&page=$page"

    private fun issue(number: Int, isPullRequest: Boolean = false, state: String = "open", user: String = """{"login":"octo"}"""): String =
        """{"number":$number,"title":"제목 $number","state":"$state","user":$user,"author_association":"OWNER","updated_at":"${Instant.parse("2026-12-24T00:00:00Z")}"${if (isPullRequest) ""","pull_request":{"url":"x"}""" else ""}}"""
}
