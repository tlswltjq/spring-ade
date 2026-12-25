package com.ade.api

import com.ade.MySqlTestConfiguration
import java.net.Socket
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.context.annotation.Import

// 다른 사이트에서 온 요청을 막는지 본다. Java의 HTTP client는 Host를 바꾸지 못하게 해서 글을 직접 보낸다.
@Tag("db")
@Import(MySqlTestConfiguration::class)
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class LocalRequestTest(
    @param:LocalServerPort private val port: Int,
) {
    @Test
    @DisplayName("이 컴퓨터의 이름으로 온 요청만 받는다. 화면, API, 지표가 모두 같다")
    fun acceptsLocalHostOnly() {
        listOf("localhost:$port", "LOCALHOST:$port", "127.0.0.1:$port", "[::1]:$port", "localhost").forEach { assertEquals(200, status("GET", "/resources", it), it) }
        listOf("evil.example:$port", "127.0.0.1.evil.example", "localhost.evil.example", "192.168.0.2:$port").forEach { host ->
            listOf("/ui/tasks", "/resources", "/actuator/prometheus", "/ui/style.css").forEach { assertEquals(403, status("GET", it, host), "$host $it") }
        }
    }

    @Test
    @DisplayName("바꾸는 요청은 다른 사이트에서 보냈으면 거절한다. browser가 아니면 header가 없어 받는다")
    fun rejectsOtherSites() {
        val host = "localhost:$port"
        // 없는 작업이라 받으면 404다.
        fun cancel(vararg headers: String): Int = status("POST", "/tasks/none/cancel", host, *headers)
        assertEquals(404, cancel())
        assertEquals(404, cancel("Sec-Fetch-Site: same-origin", "Origin: http://$host"))
        assertEquals(404, cancel("Sec-Fetch-Site: none"))
        assertEquals(404, cancel("Origin: http://$host"))
        listOf("cross-site", "same-site").forEach { assertEquals(403, cancel("Sec-Fetch-Site: $it"), it) }
        listOf("https://evil.example", "http://localhost:3000", "http://localhost", "https://$host", "null").forEach { assertEquals(403, cancel("Origin: $it"), it) }
        assertEquals(403, status("PUT", "/agents/backend", host, "Origin: https://evil.example"))
        // 다른 사이트의 link를 눌러 여는 것은 된다. 읽기만 한다.
        assertEquals(200, status("GET", "/ui/tasks", host, "Sec-Fetch-Site: cross-site"))
    }

    @Test
    @DisplayName("거절은 다른 오류와 같은 모양이고, 화면은 다른 사이트에 끼워 넣을 수 없다")
    fun answersWithProblem() {
        val rejected: String = send("GET", "/ui/tasks", "evil.example")
        assertTrue("application/problem+json" in rejected && "\"code\":\"ADE-040\"" in rejected, rejected)
        assertTrue("frame-ancestors 'none'" in send("GET", "/ui/tasks", "localhost:$port"))
    }

    private fun status(method: String, path: String, host: String, vararg headers: String): Int = send(method, path, host, *headers).substringAfter(' ').take(3).toInt()

    private fun send(method: String, path: String, host: String, vararg headers: String): String = Socket("127.0.0.1", port).use { socket ->
        val lines: List<String> = listOf("$method $path HTTP/1.1", "Host: $host", "Connection: close", "Content-Length: 0") + headers
        socket.getOutputStream().write((lines.joinToString("\r\n") + "\r\n\r\n").toByteArray())
        socket.getInputStream().readAllBytes().decodeToString()
    }
}
