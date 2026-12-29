package com.ade.storage

import com.ade.domain.GitHubUnavailableException
import com.ade.domain.PullRequestTalk
import com.ade.domain.Remark
import com.sun.net.httpserver.HttpServer
import java.io.IOException
import java.net.InetSocketAddress
import java.util.concurrent.ConcurrentHashMap
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test

class HttpPullRequestCommentsTest {
    // 주소마다 돌려줄 목록. 없으면 빈 목록이다.
    private val answers: MutableMap<String, List<String>> = ConcurrentHashMap()

    // 본문을 보내다가 연결이 끊긴다.
    @Volatile
    private var isCut = false
    private val server: HttpServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
    private val comments = HttpPullRequestComments(testGitHubApi("http://127.0.0.1:${server.address.port}"))

    @BeforeEach
    fun start() {
        server.createContext("/") { exchange ->
            val page: Int = exchange.requestURI.query.substringAfter("&page=").toInt()
            val body: String = answers[exchange.requestURI.path].orEmpty().drop((page - 1) * 100).take(100).joinToString(",", "[", "]")
            exchange.responseHeaders.add("Content-Type", "application/json")
            if (isCut) {
                exchange.sendResponseHeaders(200, 1000)
                exchange.responseBody.write(body.toByteArray())
                throw IOException("끊겼다")
            }
            exchange.sendResponseHeaders(200, body.toByteArray().size.toLong())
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
            """{"id":1,"html_url":"r1","body":"/ade 고친다","user":{"login":"octo","id":7},"author_association":"OWNER","submitted_at":"2026-01-01T00:05:00Z","state":"COMMENTED"}""",
            """{"id":2,"html_url":"r2","body":"쓰는 중","user":{"login":"octo"},"author_association":"OWNER","state":"PENDING"}""",
            """{"id":3,"html_url":"r3","body":"","user":null,"author_association":"NONE","submitted_at":"2026-01-01T00:07:00Z","state":"APPROVED"}""",
        )
        answers["/repos/octo/sample/pulls/3/comments"] = listOf(line("l1", review = 1, number = 12), line("l2", review = 2, number = 1), line("l3", review = 3, number = null))

        val found: List<Remark> = comments.findAll(SAMPLE, 3)

        assertEquals(
            listOf("c1 00:01 null", "r1 00:05 null", "l1 00:05 a.kt:12", "l3 00:07 a.kt:null", "c2 00:09 null"),
            found.map { "${it.url} ${it.writtenAt.toString().substring(11, 16)} ${it.line?.let { line -> "${line.path}:${line.number}" }}" },
        )
        assertEquals("ghost false null", found[3].author.let { "${it.login} ${it.trusted} ${it.id}" })
        assertEquals(7, found.first { it.url == "r1" }.author.id)
    }

    @Test
    @DisplayName("리뷰의 결정과 리뷰한 commit을 읽는다. 글 없이 한 결정도 읽고, 사람마다 마지막 결정만 유효하다")
    fun readsReviews() {
        fun review(id: Int, login: String, state: String, body: String = "", commit: String? = "c$id"): String =
            """{"id":$id,"html_url":"r$id","body":"$body","user":{"login":"$login","id":7},"author_association":"OWNER","submitted_at":"2026-01-01T00:0$id:00Z","state":"$state","commit_id":${commit?.let { "\"$it\"" }}}"""
        answers["/repos/octo/sample/pulls/3/reviews"] = listOf(
            review(1, "octo", "CHANGES_REQUESTED", body = "이름을 줄여 줘"),
            review(2, "Octo", "APPROVED"),
            review(3, "octo", "COMMENTED", body = "고마워요"),
            review(4, "mate", "DISMISSED", commit = null),
            review(5, "octo", "PENDING"),
        )
        answers["/repos/octo/sample/pulls/3/comments"] = listOf(line("l1", review = 1, number = 12))

        val talk: PullRequestTalk = comments.read(SAMPLE, 3)

        assertEquals(listOf("r1 CHANGES_REQUESTED c1", "r2 APPROVED c2", "r4 DISMISSED null"), talk.reviews.map { "${it.url} ${it.verdict} ${it.review?.commit}" })
        assertEquals(listOf("r2", "r4"), talk.verdicts.map { it.url })
        // 줄에 단 댓글은 어느 리뷰의 것인지 알지만 그 자체가 결정은 아니다.
        assertEquals(listOf("r1 CHANGES_REQUESTED CHANGES_REQUESTED", "l1 CHANGES_REQUESTED null", "r3 COMMENTED null"), talk.remarks.map { "${it.url} ${it.review?.state} ${it.verdict}" })
    }

    @Test
    @DisplayName("본문을 받다가 끊기거나 닿지 않으면 기다리면 풀리는 것으로 알린다")
    fun distinguishesOutage() {
        isCut = true
        assertThrows(GitHubUnavailableException::class.java) { comments.findAll(SAMPLE, 3) }
        server.stop(0)
        assertThrows(GitHubUnavailableException::class.java) { comments.findAll(SAMPLE, 3) }
    }

    private fun comment(url: String, body: String, time: String): String =
        """{"html_url":"$url","body":"${body.replace("\n", "\\n")}","user":{"login":"octo"},"author_association":"OWNER","created_at":"2026-01-01T$time:00Z"}"""

    private fun line(url: String, review: Int, number: Int?): String =
        """{"html_url":"$url","body":"줄","user":null,"author_association":"NONE","created_at":"2026-01-01T00:00:00Z","pull_request_review_id":$review,"path":"a.kt","line":$number,"diff_hunk":"@@"}"""
}
