package com.ade.api

import java.net.Socket
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse

// 앞의 proxy가 넘기는 것처럼 Host를 정해 보내고 cookie를 기억한다. Java의 HTTP client는 Host를 바꾸지 못하게 한다.
class RawBrowser(
    private val port: Int,
    private val host: String,
) {
    val cookies: MutableMap<String, String> = mutableMapOf()

    fun get(path: String, vararg headers: String): RawResponse = send("GET", path, null, *headers)

    // 화면의 버튼처럼 form을 보낸다.
    fun post(path: String, form: Map<String, String> = emptyMap(), vararg headers: String): RawResponse =
        send("POST", path, form.entries.joinToString("&") { "${it.key}=${URLEncoder.encode(it.value, Charsets.UTF_8)}" }, "Content-Type: application/x-www-form-urlencoded", *headers)

    fun send(method: String, path: String, body: String?, vararg headers: String): RawResponse = Socket("127.0.0.1", port).use { socket ->
        val content: ByteArray = body.orEmpty().toByteArray()
        val lines: List<String> = listOf("$method $path HTTP/1.1", "Connection: close", "Content-Length: ${content.size}") +
            listOfNotNull("Host: $host".takeIf { headers.none { header -> header.startsWith("Host:") } }) +
            listOfNotNull(cookies.takeIf { it.isNotEmpty() }?.entries?.joinToString("; ", "Cookie: ") { "${it.key}=${it.value}" }) + headers
        socket.getOutputStream().write((lines.joinToString("\r\n") + "\r\n\r\n").toByteArray() + content)
        RawResponse(socket.getInputStream().readAllBytes().decodeToString())
    }.also { response -> response.headers("Set-Cookie").map { it.substringBefore(";") }.forEach { cookies[it.substringBefore("=")] = it.substringAfter("=") } }

    // 로그인 버튼을 누르고 GitHub에 다녀온다. 돌아온 요청의 응답이다.
    fun logIn(): RawResponse = get(authorize(get("/oauth2/authorization/github").location))

    // 그 화면의 form에 숨어 있는 CSRF token.
    fun csrf(path: String): Map<String, String> = mapOf("_csrf" to Regex("name=\"_csrf\" value=\"([^\"]+)\"").find(get(path).body)!!.groupValues[1])
}

// GitHub의 로그인 화면을 열어 허락하고, 돌려보내는 주소의 경로를 받는다.
fun authorize(url: String): String {
    val answer: HttpResponse<Void> = HttpClient.newHttpClient().send(HttpRequest.newBuilder(URI(url)).build(), HttpResponse.BodyHandlers.discarding())
    return URI(answer.headers().firstValue("Location").orElseThrow()).let { "${it.path}?${it.rawQuery}" }
}

class RawResponse(private val text: String) {
    val status: Int = text.substringAfter(' ').take(3).toInt()
    val head: String = text.substringBefore("\r\n\r\n")
    val body: String = text.substringAfter("\r\n\r\n")

    fun headers(name: String): List<String> = head.lines().filter { it.startsWith("$name:", ignoreCase = true) }.map { it.substringAfter(":").trim() }

    fun header(name: String): String? = headers(name).firstOrNull()

    val location: String get() = checkNotNull(header("Location")) { text }

    override fun toString(): String = text
}
