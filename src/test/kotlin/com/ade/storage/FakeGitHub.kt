package com.ade.storage

import com.ade.domain.GitHubConnection
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.net.URLDecoder
import java.util.concurrent.CopyOnWriteArrayList
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper

// 이 컴퓨터에 띄운 가짜 GitHub REST API. 저장소 octo/sample의 이슈를 돌려주고, PR을 기억한다.
class FakeGitHub : AutoCloseable {
    // 이슈 번호와 본문. 글쓴이는 저장소의 소유자다.
    val issues: MutableMap<Int, String> = mutableMapOf()

    // 받은 PR 생성 요청.
    val pullRequests: MutableList<JsonNode> = CopyOnWriteArrayList()

    // 받은 Authorization header.
    val authorizations: MutableSet<String?> = mutableSetOf()

    // 이 값이 있으면 PR 요청에 이 상태로 답한다.
    @Volatile
    var failure: Int? = null

    // failure로 답할 때 함께 넣는 errors.
    @Volatile
    var errors: List<Map<String, String>> = emptyList()

    private val json: JsonMapper = JsonMapper.builder().build()
    private val server: HttpServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)

    val url: String = "http://127.0.0.1:${server.address.port}"

    init {
        server.createContext("/repos/octo/sample/issues/") { exchange ->
            authorizations += exchange.requestHeaders.getFirst("Authorization")
            val path: String = exchange.requestURI.path.substringAfter("/issues/")
            val body: String? = issues[path.substringBefore("/").toInt()]
            when {
                body == null -> exchange.answer(404, mapOf("message" to "Not Found"))
                path.endsWith("/comments") -> exchange.answer(200, emptyList<Any>())
                else -> exchange.answer(200, mapOf("title" to "제목", "body" to body, "user" to mapOf("login" to "octo"), "author_association" to "OWNER"))
            }
        }
        server.createContext("/repos/octo/sample/pulls") { exchange ->
            authorizations += exchange.requestHeaders.getFirst("Authorization")
            when {
                failure != null -> exchange.answer(failure!!, mapOf("message" to "거절", "errors" to errors))
                exchange.requestMethod == "POST" -> {
                    val request: JsonNode = json.readTree(exchange.requestBody)
                    val head: String = request["head"].asString()
                    if (pullRequests.any { it["head"].asString() == head }) {
                        val error = mapOf("resource" to "PullRequest", "code" to "custom", "message" to "A pull request already exists for octo:$head.")
                        exchange.answer(422, mapOf("message" to "Validation Failed", "errors" to listOf(error)))
                    } else {
                        pullRequests.add(request)
                        exchange.answer(201, mapOf("html_url" to "$PR_URL/${pullRequests.size}"))
                    }
                }
                else -> {
                    val query: Map<String, String> = exchange.requestURI.rawQuery.split("&")
                        .associate { it.substringBefore("=") to URLDecoder.decode(it.substringAfter("="), Charsets.UTF_8) }
                    check(query["state"] == "all")
                    val found = pullRequests.withIndex().filter { "octo:${it.value["head"].asString()}" == query["head"] }
                    exchange.answer(200, found.map { mapOf("html_url" to "$PR_URL/${it.index + 1}") })
                }
            }
        }
        server.start()
    }

    fun connection(gitUrl: String = ""): GitHubConnection = GitHubConnection(url, gitUrl, TOKEN)

    override fun close() = server.stop(0)

    private fun HttpExchange.answer(status: Int, body: Any) {
        val bytes: ByteArray = json.writeValueAsBytes(body)
        responseHeaders.add("Content-Type", "application/json; charset=utf-8")
        sendResponseHeaders(status, bytes.size.toLong())
        responseBody.use { it.write(bytes) }
    }

    companion object {
        const val TOKEN = "github-token"
        const val PR_URL = "https://github.com/octo/sample/pull"
    }
}
