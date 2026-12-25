package com.ade.storage

import com.ade.domain.GitHubConnection
import com.ade.domain.Remark
import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.util.concurrent.ConcurrentHashMap
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test

class HttpPullRequestCommentsTest {
    // 주소마다 돌려줄 목록. 없으면 빈 목록이다.
    private val answers: MutableMap<String, List<String>> = ConcurrentHashMap()
    private var written = ""
    private var writeStatus = 201
    private val server: HttpServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
    private val comments = HttpPullRequestComments(GitHubConnection("http://127.0.0.1:${server.address.port}", "", "token"))

    @BeforeEach
    fun start() {
        server.createContext("/") { exchange ->
            val isWrite: Boolean = exchange.requestMethod == "POST"
            if (isWrite) written = "${exchange.requestURI} ${exchange.requestBody.readAllBytes().decodeToString()}"
            val page: Int = exchange.requestURI.query?.substringAfter("&page=")?.toInt() ?: 1
            val body: String = if (isWrite) "{}" else answers[exchange.requestURI.path].orEmpty().drop((page - 1) * 100).take(100).joinToString(",", "[", "]")
            exchange.responseHeaders.add("Content-Type", "application/json")
            exchange.sendResponseHeaders(if (isWrite) writeStatus else 200, body.toByteArray().size.toLong())
            exchange.responseBody.use { it.write(body.toByteArray()) }
        }
        server.start()
    }

    @AfterEach
    fun stop() = server.stop(0)

    @Test
    @DisplayName("댓글, review의 글, 줄에 단 댓글을 쓴 차례대로 읽는다. 줄에 단 댓글은 review를 제출한 때로 보고, 제출하지 않은 것은 뺀다")
    fun readsRemarks() {
        answers["/repos/octo/sample/issues/3/comments"] = listOf(comment("c1", "먼저", "00:01"), comment("c2", "나중", "00:09"))
        answers["/repos/octo/sample/pulls/3/reviews"] = listOf(
            """{"id":1,"html_url":"r1","body":"/ade 고친다","user":{"login":"octo"},"author_association":"OWNER","submitted_at":"2026-01-01T00:05:00Z","state":"COMMENTED"}""",
            """{"id":2,"html_url":"r2","body":"쓰는 중","user":{"login":"octo"},"author_association":"OWNER","state":"PENDING"}""",
            """{"id":3,"html_url":"r3","body":"","user":null,"author_association":"NONE","submitted_at":"2026-01-01T00:07:00Z","state":"APPROVED"}""",
        )
        answers["/repos/octo/sample/pulls/3/comments"] = listOf(line("l1", review = 1, number = 12), line("l2", review = 2, number = 1), line("l3", review = 3, number = null))

        val found: List<Remark> = comments.findAll("octo/sample", 3)

        assertEquals(
            listOf("c1 00:01 null", "r1 00:05 null", "l1 00:05 a.kt:12", "l3 00:07 a.kt:null", "c2 00:09 null"),
            found.map { "${it.url} ${it.writtenAt.toString().substring(11, 16)} ${it.line?.let { line -> "${line.path}:${line.number}" }}" },
        )
        assertEquals("ghost false", found[3].author.let { "${it.login} ${it.trusted}" })
    }

    @Test
    @DisplayName("100개가 넘는 댓글에서도 표시를 찾고, 이슈의 댓글로 단다. 거절하면 예외다")
    fun writes() {
        answers["/repos/octo/sample/issues/3/comments"] = List(100) { comment("c$it", "글", "00:01") } + comment("last", "<!-- ade:cmt_1 -->\n답", "00:02")
        assertTrue(comments.contains("octo/sample", 3, "<!-- ade:cmt_1 -->"))
        assertFalse(comments.contains("octo/sample", 3, "<!-- ade:cmt_2 -->"))

        comments.write("octo/sample", 3, "답")
        assertEquals("""/repos/octo/sample/issues/3/comments {"body":"답"}""", written)

        writeStatus = 403
        assertThrows(IllegalStateException::class.java) { comments.write("octo/sample", 3, "답") }
    }

    private fun comment(url: String, body: String, time: String): String =
        """{"html_url":"$url","body":"${body.replace("\n", "\\n")}","user":{"login":"octo"},"author_association":"OWNER","created_at":"2026-01-01T$time:00Z"}"""

    private fun line(url: String, review: Int, number: Int?): String =
        """{"html_url":"$url","body":"줄","user":null,"author_association":"NONE","created_at":"2026-01-01T00:00:00Z","pull_request_review_id":$review,"path":"a.kt","line":$number,"diff_hunk":"@@"}"""
}
