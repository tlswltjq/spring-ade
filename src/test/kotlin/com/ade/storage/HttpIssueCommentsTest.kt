package com.ade.storage

import com.ade.domain.GitHubConnection
import com.ade.domain.PostedComment
import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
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
    private val requests: MutableList<String> = CopyOnWriteArrayList()
    private val server: HttpServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
    private val comments = HttpIssueComments(GitHubConnection("http://127.0.0.1:${server.address.port}", "", "token"))

    @BeforeEach
    fun start() {
        server.createContext("/") { exchange ->
            val isWrite: Boolean = exchange.requestMethod == "POST"
            requests += "${exchange.requestURI} ${exchange.requestBody.readAllBytes().decodeToString()}".trim()
            val page: Int = exchange.requestURI.query?.substringAfter("&page=")?.toInt() ?: 1
            val body: String = if (isWrite) "{}" else answers.drop((page - 1) * 100).take(100).joinToString(",", "[", "]")
            exchange.responseHeaders.add("Content-Type", "application/json")
            exchange.sendResponseHeaders(if (isWrite) writeStatus else 200, body.toByteArray().size.toLong())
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

        val found: List<PostedComment> = comments.findSince("octo/sample", Instant.parse("2026-01-01T00:00:00Z"))

        assertEquals(
            listOf(1, 2).map { "/repos/octo/sample/issues/comments?since=2026-01-01T00:00:00Z&sort=updated&direction=asc&per_page=100&page=$it" },
            requests,
        )
        assertEquals(101, found.size)
        assertEquals(
            listOf("3 false octo true 2026-01-01T00:01:00Z 2026-01-01T00:02:00Z 댓글", "4 true ghost false 2026-01-01T00:01:00Z 2026-01-01T00:02:00Z 댓글"),
            found.takeLast(2).map { "${it.issueNumber} ${it.isPullRequest} ${it.remark.author.login} ${it.remark.author.trusted} ${it.remark.writtenAt} ${it.updatedAt} ${it.remark.body}" },
        )
    }

    @Test
    @DisplayName("100개가 넘는 댓글에서도 표시를 찾고, 댓글을 단다. 거절하면 예외다")
    fun writes() {
        answers = List(100) { comment("c$it", number = 3) } + comment("last", number = 3, body = "<!-- ade:cmt_1 -->\\n답")
        assertTrue(comments.contains("octo/sample", 3, "<!-- ade:cmt_1 -->"))
        assertFalse(comments.contains("octo/sample", 3, "<!-- ade:cmt_2 -->"))

        comments.write("octo/sample", 3, "답")
        assertEquals("""/repos/octo/sample/issues/3/comments {"body":"답"}""", requests.last())

        writeStatus = 403
        assertThrows(IllegalStateException::class.java) { comments.write("octo/sample", 3, "답") }
    }

    private fun comment(url: String, number: Int, body: String = "댓글", user: String = """{"login":"octo"}""", association: String = "OWNER"): String =
        """{"html_url":"$url","issue_url":"https://api.github.com/repos/octo/sample/issues/$number","body":"$body","user":$user,"author_association":"$association",""" +
            """"created_at":"2026-01-01T00:01:00Z","updated_at":"2026-01-01T00:02:00Z"}"""
}
