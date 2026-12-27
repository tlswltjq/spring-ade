package com.ade.storage

import com.ade.domain.GitHubConnection
import com.sun.net.httpserver.Filter
import com.sun.net.httpserver.HttpContext
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.net.URLDecoder
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.Executors
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper

// 이 컴퓨터에 띄운 가짜 GitHub REST API. 저장소 octo/sample의 이슈를 돌려주고, PR을 기억한다.
// 체험(demo/)도 이것을 쓴다. 그때는 address와 webUrl(화면의 주소)을 정해 준다.
class FakeGitHub(
    address: InetSocketAddress = InetSocketAddress("127.0.0.1", 0),
    private val webUrl: String = "https://github.com",
) : AutoCloseable {
    // 이슈 번호와 본문. 글쓴이는 저장소의 소유자다.
    val issues: MutableMap<Int, String> = ConcurrentHashMap()

    // 이슈 번호와 제목. 없으면 "제목"이다.
    val titles: MutableMap<Int, String> = ConcurrentHashMap()

    // 받은 PR 생성 요청.
    val pullRequests: MutableList<JsonNode> = CopyOnWriteArrayList()

    // PR의 번호마다 바뀐 값. 없으면 열려 있다. 예: "merged_at" to "2026-01-01T00:00:00Z". 연 때(created_at)도 바꿀 수 있다.
    val changes: MutableMap<Int, Map<String, String>> = ConcurrentHashMap()

    // branch의 마지막 commit.
    @Volatile
    var headOf: (String) -> String = { "0".repeat(40) }

    // branch의 PR을 병합할 수 있는지. 충돌하면 false고, 아직 계산하지 않았으면 null이다. 이미 병합한 PR에는 늘 null로 답한다.
    @Volatile
    var mergeableOf: (String) -> Boolean? = { true }

    // PR의 commit마다 글쓴이의 email과 부모의 수.
    @Volatile
    var commits: List<Pair<String, Int>> = emptyList()

    // commit마다 CI의 결과(conclusion). null이면 아직 돌고 있다.
    @Volatile
    var ciOf: (String) -> String? = { "success" }

    // 실패한 job의 로그. 줄마다 시각을 붙이고, 진짜처럼 BOM으로 시작해 내준다.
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

    // PR이 마지막으로 바뀐 때. 열거나 댓글을 달거나 commit을 더하면 바뀐다.
    private val updatedAt: MutableMap<Int, Instant> = ConcurrentHashMap()

    // PR마다 마지막으로 답한 commit. 달라졌으면 그사이 push한 것이다.
    private val heads: MutableMap<Int, String> = ConcurrentHashMap()

    // 댓글마다 쓴 때.
    private val times: MutableMap<String, Instant> = ConcurrentHashMap()

    // true면 PR의 댓글도 실제로 쓴 때로 답한다. 아니면 차례대로 1초씩 늘어나는 옛 시각이다.
    @Volatile
    var datesPullRequestComments = false

    // 댓글을 단 뒤에 할 일. false면 답하지 않고 연결을 끊는다.
    @Volatile
    var afterComment: () -> Boolean = { true }

    // 요청마다 답하기 전에 할 일. false면 요청을 처리하지 않는다. 그때는 스스로 답하거나 연결을 끊는다.
    @Volatile
    var intercept: (HttpExchange) -> Boolean = { true }

    private val json: JsonMapper = JsonMapper.builder().build()
    private val server: HttpServer = HttpServer.create(address, 0)

    val url: String = "http://127.0.0.1:${server.address.port}"

    private val contexts: MutableList<HttpContext> = mutableListOf()

    init {
        contexts += server.createContext("/repos/octo/sample") { exchange ->
            if (exchange.requestURI.path == "/repos/octo/sample") exchange.answer(200, mapOf("full_name" to "octo/sample")) else exchange.answer(404, mapOf("message" to "Not Found"))
        }
        contexts += server.createContext("/repos/octo/sample/issues/") { exchange ->
            authorizations += exchange.requestHeaders.getFirst("Authorization")
            val path: String = exchange.requestURI.path.substringAfter("/issues/")
            if (path == "comments") return@createContext postedComments(exchange)
            val body: String? = issues[path.substringBefore("/").toInt()]
            when {
                path.endsWith("/comments") -> comments(exchange, path.substringBefore("/").toInt())
                body == null -> exchange.answer(404, mapOf("message" to "Not Found"))
                else -> exchange.answer(200, mapOf("title" to (titles[path.toInt()] ?: "제목"), "body" to body, "user" to mapOf("login" to "octo"), "author_association" to "OWNER"))
            }
        }
        contexts += server.createContext("/repos/octo/sample/pulls") { exchange ->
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
                    exchange.answer(200, found.map { mapOf("html_url" to "$webUrl/octo/sample/pull/${it.index + 1}") })
                }
            }
        }
        // 실행의 번호는 commit이다. 실행마다 job이 하나다.
        contexts += server.createContext("/repos/octo/sample/actions/") { exchange ->
            authorizations += exchange.requestHeaders.getFirst("Authorization")
            val path: String = exchange.requestURI.path.substringAfter("/actions/")
            when {
                path == "runs" -> {
                    val commit: String = exchange.requestURI.query.substringAfter("head_sha=").substringBefore("&")
                    val conclusion: String? = ciOf(commit)
                    val run: Map<String, Any?> = mapOf(
                        "id" to 1, "workflow_id" to 1, "run_number" to 1, "event" to "pull_request", "head_repository" to mapOf("full_name" to "octo/sample"),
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
        contexts += server.createContext("/logs/") { exchange ->
            logAuthorizations += exchange.requestHeaders.getFirst("Authorization")
            val bytes: ByteArray = ciLog.lines().joinToString("\n", prefix = "\uFEFF") { "2026-01-01T00:00:00.1234567Z $it" }.toByteArray()
            exchange.responseHeaders.add("Content-Type", "text/plain")
            exchange.sendResponseHeaders(if (exchange.requestURI.rawQuery == "signature=a%2Fb") 200 else 403, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        val interceptor: Filter = object : Filter() {
            override fun doFilter(exchange: HttpExchange, chain: Chain) {
                if (intercept(exchange)) chain.doFilter(exchange)
            }

            override fun description(): String = "intercept"
        }
        contexts.forEach { it.filters += interceptor }
        // 요청 하나가 기다려도 다른 요청에 답한다.
        server.executor = Executors.newVirtualThreadPerTaskExecutor()
        server.start()
    }

    private fun read(exchange: HttpExchange) {
        val number: Int = exchange.requestURI.path.substringAfterLast('/').toInt()
        val branch: String = pullRequests.getOrNull(number - 1)?.get("head")?.asString() ?: return exchange.answer(404, mapOf("message" to "Not Found"))
        val change: Map<String, String> = changes[number].orEmpty()
        val head: String = headOf(branch)
        if (heads.put(number, head) != head) updatedAt[number] = Instant.now().truncatedTo(ChronoUnit.SECONDS)
        exchange.answer(
            200,
            mapOf("html_url" to "$webUrl/octo/sample/pull/$number", "head" to mapOf("sha" to head), "created_at" to (change["created_at"] ?: "2026-01-01T00:00:00Z"), "updated_at" to "${lastChange(number, change)}",
                "merged_at" to change["merged_at"], "closed_at" to change["closed_at"], "mergeable" to if ("merged_at" in change) null else mergeableOf(branch)),
        )
    }

    private fun lastChange(number: Int, change: Map<String, String>): Instant =
        (listOf(updatedAt.getValue(number)) + listOfNotNull(change["merged_at"], change["closed_at"]).map { Instant.parse(it) }).max()

    // GitHub의 시각은 초 단위다.
    fun comment(number: Int, body: String) {
        comments.compute(number) { _, before ->
            times["$number-${before.orEmpty().size}"] = Instant.now().truncatedTo(ChronoUnit.SECONDS)
            before.orEmpty() + body
        }
        updatedAt[number] = Instant.now().truncatedTo(ChronoUnit.SECONDS)
    }

    // 이슈와 PR의 댓글 모두. 쓴 뒤에 고치지 않은 것으로 본다.
    private fun postedComments(exchange: HttpExchange) {
        val query: Map<String, String> = exchange.requestURI.query.split("&").associate { it.substringBefore("=") to it.substringAfter("=") }
        val since: Instant = Instant.parse(query.getValue("since"))
        val found: List<Map<String, Any>> = comments.keys.flatMap { describe(it) }.filter { !Instant.parse(it.getValue("updated_at").toString()).isBefore(since) }.sortedBy { it.getValue("updated_at").toString() }
        exchange.answer(200, found.drop((query.getValue("page").toInt() - 1) * 100).take(100))
    }

    private fun describe(number: Int): List<Map<String, Any>> = comments[number].orEmpty().mapIndexed { index, body ->
        val url: String = "$webUrl/octo/sample/${if (number in issues) "issues" else "pull"}/$number#issuecomment-$index"
        val writtenAt = "${Instant.parse("2026-01-01T00:00:00Z").plusSeconds(index + 1L)}"
        // 이슈의 댓글은 쓴 때가 맞아야 한다. 서버가 처음 보기 전의 것인지 가린다.
        val time: String = times["$number-$index"]?.takeIf { number in issues || datesPullRequestComments }?.toString() ?: writtenAt
        mapOf("html_url" to url, "issue_url" to "https://api.github.com/repos/octo/sample/issues/$number", "body" to body, "user" to mapOf("login" to "octo"), "author_association" to "OWNER",
            "created_at" to time, "updated_at" to time)
    }

    // PR의 댓글을 쓴 때는 차례대로 1초씩 늘어난다.
    private fun comments(exchange: HttpExchange, number: Int) {
        if (exchange.requestMethod == "POST") {
            comment(number, json.readTree(exchange.requestBody)["body"].asString())
            return if (afterComment()) exchange.answer(201, emptyMap<String, Any>()) else exchange.close()
        }
        val page: Int = exchange.requestURI.query.substringAfter("&page=").toInt()
        val found: List<Map<String, Any>> = describe(number)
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
            if (pullRequests.any { it["head"].asString() == head }) null else pullRequests.apply { add(request) }.size.also { updatedAt[it] = Instant.now().truncatedTo(ChronoUnit.SECONDS) }
        }
        if (!afterOpen()) return exchange.close()
        if (number == null) {
            val error = mapOf("resource" to "PullRequest", "code" to "custom", "message" to "A pull request already exists for octo:$head.")
            exchange.answer(422, mapOf("message" to "Validation Failed", "errors" to listOf(error)))
        } else {
            exchange.answer(201, mapOf("html_url" to "$webUrl/octo/sample/pull/$number"))
        }
    }

    // 같은 주소에서 다른 것도 내준다.
    fun serve(path: String, handler: (HttpExchange) -> Unit) {
        server.createContext(path) { handler(it) }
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
        const val ISSUE_URL = "https://github.com/octo/sample/issues"
        const val PR_URL = "https://github.com/octo/sample/pull"
    }
}
