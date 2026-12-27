package com.ade

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.net.URLDecoder
import java.net.URLEncoder
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors

// GitHub의 로그인처럼 답하는 서버. authorize를 열면 묻지 않고 바로 허락한 것으로 본다.
class FakeLoginServer : AutoCloseable {
    private val server: HttpServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
    val url: String = "http://127.0.0.1:${server.address.port}"

    // 로그인하는 사람. id와 이름이다.
    @Volatile
    var user: Pair<Long, String> = OPERATOR to "octocat"

    // 줄 token의 기한. null이면 기한이 없고, 새로 받을 token도 없다.
    @Volatile
    var expiresIn: Int? = 28_800

    @Volatile
    var refusesRefresh: Boolean = false

    // 준 access token과 refresh token 모두.
    val tokens: MutableList<String> = CopyOnWriteArrayList()

    // token을 달라고 받은 form.
    val exchanges: MutableList<Map<String, String>> = CopyOnWriteArrayList()

    private val refreshable: MutableSet<String> = ConcurrentHashMap.newKeySet()

    // code마다 authorize에서 받은 것.
    private val codes: MutableMap<String, Map<String, String>> = ConcurrentHashMap()

    init {
        server.createContext("/login/oauth/authorize") { exchange -> exchange.use { authorize(it) } }
        server.createContext("/login/oauth/access_token") { exchange -> exchange.use { answerToken(it) } }
        server.createContext("/user") { exchange -> exchange.use { answerUser(it) } }
        server.createContext("/apps") { exchange -> exchange.use { answer(it, 200, "<title>Install</title>", "text/html") } }
        server.executor = Executors.newVirtualThreadPerTaskExecutor()
        server.start()
    }

    private fun authorize(exchange: HttpExchange) {
        val query: Map<String, String> = parse(exchange.requestURI.rawQuery)
        val code: String = UUID.randomUUID().toString()
        codes[code] = query
        exchange.responseHeaders.add("Location", "${query["redirect_uri"]}?code=$code&state=${URLEncoder.encode(query["state"], Charsets.UTF_8)}")
        exchange.sendResponseHeaders(302, -1)
    }

    // GitHub는 거절할 때도 200으로 답하고 이유를 error에 적는다.
    private fun answerToken(exchange: HttpExchange) {
        val form: Map<String, String> = parse(exchange.requestBody.readAllBytes().decodeToString())
        exchanges += form
        val isValid: Boolean = when {
            form["client_id"] != CLIENT_ID || form["client_secret"] != CLIENT_SECRET -> false
            form["grant_type"] == "refresh_token" -> !refusesRefresh && refreshable.remove(form["refresh_token"])
            else -> codes.remove(form["code"])?.let { it["redirect_uri"] == form["redirect_uri"] && form["code_verifier"] != null } ?: false
        }
        if (!isValid) return answer(exchange, 200, """{"error":"bad_verification_code","error_description":"The code passed is incorrect or expired."}""")
        val access = "ghu_${UUID.randomUUID()}"
        tokens += access
        val expiry: String = expiresIn?.let {
            val refresh = "ghr_${UUID.randomUUID()}"
            tokens += refresh
            refreshable += refresh
            ""","expires_in":$it,"refresh_token":"$refresh","refresh_token_expires_in":15897600"""
        }.orEmpty()
        answer(exchange, 200, """{"access_token":"$access","scope":"","token_type":"bearer"$expiry}""")
    }

    private fun answerUser(exchange: HttpExchange) {
        val isKnown: Boolean = exchange.requestHeaders.getFirst("Authorization")?.removePrefix("Bearer ") in tokens
        if (isKnown) answer(exchange, 200, """{"id":${user.first},"login":"${user.second}","name":null}""") else answer(exchange, 401, """{"message":"Bad credentials"}""")
    }

    private fun answer(exchange: HttpExchange, status: Int, body: String, type: String = "application/json") {
        exchange.responseHeaders.add("Content-Type", "$type; charset=utf-8")
        exchange.sendResponseHeaders(status, body.toByteArray().size.toLong())
        exchange.responseBody.write(body.toByteArray())
    }

    private fun parse(form: String): Map<String, String> =
        form.split("&").associate { URLDecoder.decode(it.substringBefore("="), Charsets.UTF_8) to URLDecoder.decode(it.substringAfter("=", ""), Charsets.UTF_8) }

    override fun close() = server.stop(0)

    companion object {
        const val OPERATOR = 4242L
        const val CLIENT_ID = "Iv23client"
        const val CLIENT_SECRET = "client-secret-value"
    }
}
