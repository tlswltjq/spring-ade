package com.ade.storage

import com.ade.domain.GitHubUnavailableException
import com.ade.domain.PostedComment
import com.ade.domain.RepositoryRef
import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.time.Duration
import java.time.Instant
import java.util.concurrent.CopyOnWriteArrayList
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test

class HttpIssueCommentsTest {
    private var answers: List<String> = emptyList()
    private var writeStatus = 201
    private var readStatus = 200
    private var afterRead: () -> Unit = {}
    private val requests: MutableList<String> = CopyOnWriteArrayList()
    private val server: HttpServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
    private val comments = HttpIssueComments(testGitHubApi("http://127.0.0.1:${server.address.port}"))

    @BeforeEach
    fun start() {
        server.createContext("/") { exchange ->
            val isWrite: Boolean = exchange.requestMethod == "POST"
            requests += "${exchange.requestURI} ${exchange.requestBody.readAllBytes().decodeToString()}".trim()
            val query: String = exchange.requestURI.query.orEmpty()
            val page: Int = if ("page=" in query) query.substringAfter("&page=").toInt() else 1
            val since: String = query.substringAfter("since=", "").substringBefore("&")
            val body: String = if (isWrite) "{}" else answers.filter { it.substringAfter("updated_at\":\"").substringBefore('"') >= since }.drop((page - 1) * 100).take(100).joinToString(",", "[", "]")
            exchange.responseHeaders.add("Content-Type", "application/json")
            exchange.sendResponseHeaders(if (isWrite) writeStatus else readStatus, body.toByteArray().size.toLong())
            if (!isWrite) afterRead()
            exchange.responseBody.use { it.write(body.toByteArray()) }
        }
        server.start()
    }

    @AfterEach
    fun stop() = server.stop(0)

    @Test
    @DisplayName("저장소의 댓글을 그때부터 끝까지 읽고, 이슈의 댓글과 PR의 댓글을 가른다")
    fun readsComments() {
        answers = List(100) { comment("https://github.com/octo/sample/issues/3#issuecomment-$it", number = 3) } +
            comment("https://github.com/octo/sample/pull/4#issuecomment-100", number = 4, user = "null", association = "NONE")

        val found: List<PostedComment> = comments.findSince(SAMPLE, Instant.parse("2026-01-01T00:00:00Z"))

        assertEquals(
            listOf("00:00" to 1, "02:00" to 1, "02:00" to 2).map { (since, page) -> "/repos/octo/sample/issues/comments?since=2026-01-01T00:${since}Z&sort=updated&direction=asc&per_page=100&page=$page" },
            requests,
        )
        assertEquals(101, found.size)
        assertEquals(listOf(7L, null), found.takeLast(2).map { it.remark.author.id })
        assertEquals(
            listOf("3 false octo true 2026-01-01T00:01:00Z 2026-01-01T00:02:00Z 댓글", "4 true ghost false 2026-01-01T00:01:00Z 2026-01-01T00:02:00Z 댓글"),
            found.takeLast(2).map { "${it.issueNumber} ${it.isPullRequest} ${it.remark.author.login} ${it.remark.author.trusted} ${it.remark.writtenAt} ${it.updatedAt} ${it.remark.body}" },
        )
    }

    @Test
    @DisplayName("읽는 사이에 앞의 댓글을 고치거나 지워도 뒤의 댓글을 놓치지 않는다")
    fun readsWhileListChanges() {
        fun at(index: Int): String = Instant.parse("2026-01-01T00:00:00Z").plusSeconds(index.toLong()).toString()
        answers = List(250) { comment("https://github.com/octo/sample/issues/3#issuecomment-$it", number = 3, updatedAt = at(it)) }
        // 첫 쪽을 준 뒤 하나를 지우고 하나를 고친다.
        afterRead = {
            afterRead = {}
            answers = answers.drop(2) + comment("https://github.com/octo/sample/issues/3#issuecomment-1", number = 3, updatedAt = at(300))
        }

        val found: List<PostedComment> = comments.findSince(SAMPLE, Instant.parse("2026-01-01T00:00:00Z"))

        assertEquals(List(250) { it }.toSet(), found.map { it.remark.url.substringAfterLast('-').toInt() }.toSet())
        assertEquals("250 ${at(300)}", "${found.size} ${found.last().updatedAt}")
    }

    @Test
    @DisplayName("이슈나 PR 하나의 댓글을 100개가 넘어도 모두 읽는다")
    fun readsOne() {
        answers = List(101) { comment("https://github.com/octo/sample/pull/4#issuecomment-$it", number = 4) }

        val found: List<PostedComment> = comments.findOn(SAMPLE, 4)

        assertEquals((1..2).map { "/repos/octo/sample/issues/4/comments?per_page=100&page=$it" }, requests)
        assertEquals("101 4 true octo 7 댓글 2026-01-01T00:01:00Z", with(found.last()) { "${found.size} $issueNumber $isPullRequest ${remark.author.login} ${remark.author.id} ${remark.body} ${remark.writtenAt}" })
        readStatus = 502
        assertThrows(GitHubUnavailableException::class.java) { comments.findOn(SAMPLE, 4) }
    }

    @Test
    @DisplayName("이름이 pull인 저장소에서도 이슈와 PR을 가르고, 시각은 GitHub의 것을 쓴다")
    fun separatesByPath() {
        answers = listOf("issues", "pull").map { comment("https://github.com/octo/pull/$it/3#issuecomment-1$it", number = 3) }
        assertEquals(listOf(false, true), comments.findSince(RepositoryRef("octo/pull"), Instant.EPOCH).map { it.isPullRequest })

        val now: Instant = comments.currentTime(RepositoryRef("octo/pull"))
        assertTrue(Duration.between(now, Instant.now()).abs() < Duration.ofSeconds(5), "$now")
    }

    @Test
    @DisplayName("GitHub에 닿지 않아 시각을 읽지 못한 것과 저장소를 볼 수 없는 것을 구분한다")
    fun tellsOutageFromLostAccess() {
        readStatus = 404
        assertThrows(IllegalStateException::class.java) { comments.currentTime(SAMPLE) }
        readStatus = 502
        assertThrows(GitHubUnavailableException::class.java) { comments.currentTime(SAMPLE) }
        server.stop(0)
        assertThrows(GitHubUnavailableException::class.java) { comments.currentTime(SAMPLE) }
    }

    @Test
    @DisplayName("100개가 넘는 댓글에서도 표시를 찾고, 댓글을 단다. 거절하면 예외다")
    fun writes() {
        answers = List(100) { comment("c$it", number = 3) } + comment("last", number = 3, body = "<!-- ade:cmt_1 -->\\n답")
        assertTrue(comments.contains(SAMPLE, 3, "<!-- ade:cmt_1 -->"))
        assertFalse(comments.contains(SAMPLE, 3, "<!-- ade:cmt_2 -->"))

        comments.write(SAMPLE, 3, "답")
        assertEquals("""/repos/octo/sample/issues/3/comments {"body":"답"}""", requests.last())

        writeStatus = 403
        assertThrows(IllegalStateException::class.java) { comments.write(SAMPLE, 3, "답") }
    }

    private fun comment(url: String, number: Int, body: String = "댓글", user: String = """{"login":"octo","id":7}""", association: String = "OWNER", updatedAt: String = "2026-01-01T00:02:00Z"): String =
        """{"html_url":"$url","issue_url":"https://api.github.com/repos/octo/sample/issues/$number","body":"$body","user":$user,"author_association":"$association",""" +
            """"created_at":"2026-01-01T00:01:00Z","updated_at":"$updatedAt"}"""
}
