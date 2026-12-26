package com.ade

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import java.io.InputStream
import java.net.InetSocketAddress
import java.nio.file.Path
import java.util.concurrent.Executors

// 폴더의 저장소를 GitHub처럼 HTTP로 내주고 push도 받는다. git에 든 CGI 프로그램(git http-backend)이 답한다.
class GitHttpServer(private val root: Path) : AutoCloseable {
    private val server: HttpServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)

    val url: String = "http://127.0.0.1:${server.address.port}"

    // 요청마다 답하기 전에 할 일. false면 스스로 답하거나 연결을 끊는다.
    @Volatile
    var intercept: (HttpExchange) -> Boolean = { true }

    // 요청을 처리한 뒤에 할 일. false면 답하지 않고 연결을 끊는다.
    @Volatile
    var afterHandle: () -> Boolean = { true }

    init {
        server.createContext("/") { exchange -> exchange.use { if (intercept(it)) handle(it) } }
        server.executor = Executors.newVirtualThreadPerTaskExecutor()
        server.start()
    }

    private fun handle(exchange: HttpExchange) {
        val process: Process = ProcessBuilder("git", "http-backend").redirectError(ProcessBuilder.Redirect.DISCARD).apply {
            environment() += mapOf(
                "GIT_PROJECT_ROOT" to "$root",
                "GIT_HTTP_EXPORT_ALL" to "1",
                // 로그인한 것으로 보아야 push를 받는다.
                "REMOTE_USER" to "octo",
                "REQUEST_METHOD" to exchange.requestMethod,
                "PATH_INFO" to exchange.requestURI.path,
                "QUERY_STRING" to exchange.requestURI.rawQuery.orEmpty(),
                "CONTENT_TYPE" to exchange.requestHeaders.getFirst("Content-Type").orEmpty(),
                "HTTP_CONTENT_ENCODING" to exchange.requestHeaders.getFirst("Content-Encoding").orEmpty(),
                "GIT_PROTOCOL" to exchange.requestHeaders.getFirst("Git-Protocol").orEmpty(),
            )
        }.start()
        process.outputStream.use { exchange.requestBody.copyTo(it) }
        val answer: InputStream = process.inputStream
        var status = 200
        generateSequence { readLine(answer).takeIf { it.isNotEmpty() } }.forEach { line ->
            val (name: String, value: String) = line.split(": ", limit = 2)
            if (name == "Status") status = value.substringBefore(" ").toInt() else exchange.responseHeaders.add(name, value)
        }
        val body: ByteArray = answer.readAllBytes()
        process.waitFor()
        if (!afterHandle()) return
        exchange.sendResponseHeaders(status, if (body.isEmpty()) -1 else body.size.toLong())
        exchange.responseBody.use { it.write(body) }
    }

    private fun readLine(input: InputStream): String = buildString {
        generateSequence { input.read().takeIf { it >= 0 && it != '\n'.code } }.forEach { append(it.toChar()) }
    }.trimEnd('\r')

    override fun close() = server.stop(0)
}

private fun HttpExchange.use(action: (HttpExchange) -> Unit) = try {
    action(this)
} finally {
    close()
}
