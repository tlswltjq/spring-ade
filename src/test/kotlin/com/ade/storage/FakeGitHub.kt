package com.ade.storage

import com.ade.domain.GitHubConnection
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.net.URLDecoder
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.Executors
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper

// 이 컴퓨터에 띄운 가짜 GitHub REST API. 저장소 octo/sample의 이슈를 돌려주고, PR을 기억한다.
class FakeGitHub : AutoCloseable {
    // 이슈 번호와 본문. 글쓴이는 저장소의 소유자다.
    val issues: MutableMap<Int, String> = ConcurrentHashMap()

    // 받은 PR 생성 요청.
    val pullRequests: MutableList<JsonNode> = CopyOnWriteArrayList()

    // PR의 번호마다 바뀐 값. 없으면 열려 있다. 예: "merged_at" to "2026-01-01T00:00:00Z"
    val changes: MutableMap<Int, Map<String, String>> = ConcurrentHashMap()

    // branch의 마지막 commit.
    @Volatile
    var headOf: (String) -> String = { "0".repeat(40) }

    // PR의 commit마다 글쓴이의 email과 부모의 수.
    @Volatile
    var commits: List<Pair<String, Int>> = emptyList()

    // commit마다 CI의 결과(conclusion). null이면 아직 돌고 있다.
    @Volatile
    var ciOf: (String) -> String? = { "success" }

    // 실패한 job의 로그.
    @Volatile
    var ciLog: String = ""

    // 로그를 둔 다른 서버가 받은 Authorization header.
    val logAuthorizations: MutableSet<String?> = CopyOnWriteArraySet()

    // 받은 Authorization header.
    val authorizations: MutableSet<String?> = CopyOnWriteArraySet()

    // 이 값이 있으면 PR 요청에 이 상태로 답한다.
    @Volatile
    var failure: Int? = null

    // failure로 답할 때 함께 넣는 errors.
    @Volatile
    var errors: List<Map<String, String>> = emptyList()

    // PR을 만들기 전에 할 일. 예: 기다린다.
    @Volatile
    var beforeOpen: () -> Unit = {}

    // PR을 만든 뒤에 할 일. false면 답하지 않고 연결을 끊는다.
    @Volatile
    var afterOpen: () -> Boolean = { true }

    // PR의 번호마다 달린 댓글. 글쓴이는 저장소의 소유자다. 실제 GitHub와 달리 이슈와 PR의 번호가 겹칠 수 있다.
    val comments: MutableMap<Int, List<String>> = ConcurrentHashMap()

    // 댓글을 단 뒤에 할 일. false면 답하지 않고 연결을 끊는다.
    @Volatile
    var afterComment: () -> Boolean = { true }

    private val json: JsonMapper = JsonMapper.builder().build()
    private val server: HttpServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)

    val url: String = "http://127.0.0.1:${server.address.port}"

    init {
        server.createContext("/repos/octo/sample/issues/") { exchange ->
            authorizations += exchange.requestHeaders.getFirst("Authorization")
            val path: String = exchange.requestURI.path.substringAfter("/issues/")
            val body: String? = issues[path.substringBefore("/").toInt()]
            when {
                path.endsWith("/comments") -> comments(exchange, path.substringBefore("/").toInt())
                body == null -> exchange.answer(404, mapOf("message" to "Not Found"))
                else -> exchange.answer(200, mapOf("title" to "제목", "body" to body, "user" to mapOf("login" to "octo"), "author_association" to "OWNER"))
            }
        }
        server.createContext("/repos/octo/sample/pulls") { exchange ->
            authorizations += exchange.requestHeaders.getFirst("Authorization")
            when {
                failure != null -> exchange.answer(failure!!, mapOf("message" to "거절", "errors" to errors))
                exchange.requestMethod == "POST" -> open(exchange)
                exchange.requestURI.path.endsWith("/commits") -> commits(exchange)
                exchange.requestURI.path.endsWith("/reviews") || exchange.requestURI.path.endsWith("/comments") -> exchange.answer(200, emptyList<Any>())
                exchange.requestURI.path.substringAfterLast('/').toIntOrNull() != null -> read(exchange)
                else -> {
                    val query: Map<String, String> = exchange.requestURI.rawQuery.split("&")
                        .associate { it.substringBefore("=") to URLDecoder.decode(it.substringAfter("="), Charsets.UTF_8) }
                    check(query["state"] == "all")
                    val found = pullRequests.withIndex().filter { "octo:${it.value["head"].asString()}" == query["head"] }
                    exchange.answer(200, found.map { mapOf("html_url" to "$PR_URL/${it.index + 1}") })
                }
            }
        }
        // 실행의 번호는 commit이다. 실행마다 job이 하나다.
        server.createContext("/repos/octo/sample/actions/") { exchange ->
            authorizations += exchange.requestHeaders.getFirst("Authorization")
            val path: String = exchange.requestURI.path.substringAfter("/actions/")
            when {
                path == "runs" -> {
                    val commit: String = exchange.requestURI.query.substringAfter("head_sha=").substringBefore("&")
                    val conclusion: String? = ciOf(commit)
                    val run: Map<String, Any?> = mapOf(
                        "id" to 1, "workflow_id" to 1, "run_number" to 1, "event" to "pull_request",
                        "status" to if (conclusion == null) "in_progress" else "completed", "conclusion" to conclusion,
                    )
                    exchange.answer(200, mapOf("workflow_runs" to listOf(run)))
                }
                path.endsWith("/jobs") -> {
                    val step: Map<String, String> = mapOf("name" to "테스트", "conclusion" to "failure")
                    exchange.answer(200, mapOf("jobs" to listOf(mapOf("id" to 7, "name" to "build", "conclusion" to "failure", "steps" to listOf(step)))))
                }
                else -> {
                    exchange.responseHeaders.add("Location", "$url/logs/7?signature=a%2Fb")
                    exchange.sendResponseHeaders(302, -1)
                    exchange.close()
                }
            }
        }
        server.createContext("/logs/") { exchange ->
            logAuthorizations += exchange.requestHeaders.getFirst("Authorization")
            val bytes: ByteArray = ciLog.toByteArray()
            exchange.sendResponseHeaders(if (exchange.requestURI.rawQuery == "signature=a%2Fb") 200 else 403, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        // 요청 하나가 기다려도 다른 요청에 답한다.
        server.executor = Executors.newVirtualThreadPerTaskExecutor()
        server.start()
    }

    private fun read(exchange: HttpExchange) {
        val number: Int = exchange.requestURI.path.substringAfterLast('/').toInt()
        val branch: String = pullRequests.getOrNull(number - 1)?.get("head")?.asString() ?: return exchange.answer(404, mapOf("message" to "Not Found"))
        val change: Map<String, String> = changes[number].orEmpty()
        exchange.answer(
            200,
            mapOf("html_url" to "$PR_URL/$number", "head" to mapOf("sha" to headOf(branch)), "created_at" to "2026-01-01T00:00:00Z", "updated_at" to "${Instant.now()}",
                "merged_at" to change["merged_at"], "closed_at" to change["closed_at"]),
        )
    }

    fun comment(number: Int, body: String) {
        comments.merge(number, listOf(body), List<String>::plus)
    }

    // 쓴 때는 차례대로 1초씩 늘어난다.
    private fun comments(exchange: HttpExchange, number: Int) {
        if (exchange.requestMethod == "POST") {
            comment(number, json.readTree(exchange.requestBody)["body"].asString())
            return if (afterComment()) exchange.answer(201, emptyMap<String, Any>()) else exchange.close()
        }
        val page: Int = exchange.requestURI.query.substringAfter("&page=").toInt()
        val found: List<Map<String, Any>> = comments[number].orEmpty().mapIndexed { index, body ->
            mapOf("html_url" to "$PR_URL/$number#issuecomment-$index", "body" to body, "user" to mapOf("login" to "octo"), "author_association" to "OWNER",
                "created_at" to "${Instant.parse("2026-01-01T00:00:00Z").plusSeconds(index + 1L)}")
        }
        exchange.answer(200, found.drop((page - 1) * 100).take(100))
    }

    private fun commits(exchange: HttpExchange) {
        val page: Int = exchange.requestURI.query.substringAfter("&page=").toInt()
        val found: List<Map<String, Any>> = commits.drop((page - 1) * 100).take(100)
            .map { (email, parents) -> mapOf("commit" to mapOf("author" to mapOf("email" to email)), "parents" to List(parents) { mapOf("sha" to "1") }) }
        exchange.answer(200, found)
    }

    private fun open(exchange: HttpExchange) {
        val request: JsonNode = json.readTree(exchange.requestBody)
        beforeOpen()
        val head: String = request["head"].asString()
        // 만들었으면 PR의 번호.
        val number: Int? = synchronized(pullRequests) {
            if (pullRequests.any { it["head"].asString() == head }) null else pullRequests.apply { add(request) }.size
        }
        if (!afterOpen()) return exchange.close()
        if (number == null) {
            val error = mapOf("resource" to "PullRequest", "code" to "custom", "message" to "A pull request already exists for octo:$head.")
            exchange.answer(422, mapOf("message" to "Validation Failed", "errors" to listOf(error)))
        } else {
            exchange.answer(201, mapOf("html_url" to "$PR_URL/$number"))
        }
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
