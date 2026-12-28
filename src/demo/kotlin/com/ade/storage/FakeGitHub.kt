package com.ade.storage

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.util.concurrent.Executors

// 이 컴퓨터에 띄운 가짜 GitHub REST API. 저장소는 octo/sample 하나이고, token은 보지 않는다.
// 체험(demo/)도 이것을 쓴다. 그때는 address와 webUrl(화면의 주소)을 정해 준다.
class FakeGitHub private constructor(
    private val server: HttpServer,
    webUrl: String,
) : FakeRepository("octo/sample", webUrl, logUrl = { "http://127.0.0.1:${server.address.port}/logs" }), AutoCloseable {
    constructor(address: InetSocketAddress = InetSocketAddress("127.0.0.1", 0), webUrl: String = "https://github.com") : this(HttpServer.create(address, 0), webUrl)

    // 요청마다 답하기 전에 할 일. false면 요청을 처리하지 않는다. 그때는 스스로 답하거나 연결을 끊는다.
    @Volatile
    var intercept: (HttpExchange) -> Boolean = { true }

    val url: String = "http://127.0.0.1:${server.address.port}"

    init {
        server.createContext("/repos/octo/sample") { exchange -> if (intercept(exchange)) answer(exchange, exchange.requestURI.path.removePrefix("/repos/octo/sample")) }
        server.createContext("/logs/") { exchange -> if (intercept(exchange)) answerLog(exchange) }
        pictureUrl = "$url/pictures"
        server.createContext("/pictures/") { exchange -> answerPicture(exchange) }
        // 요청 하나가 기다려도 다른 요청에 답한다.
        server.executor = Executors.newVirtualThreadPerTaskExecutor()
        server.start()
    }

    // 같은 주소에서 다른 것도 내준다.
    fun serve(path: String, handler: (HttpExchange) -> Unit) {
        server.createContext(path) { handler(it) }
    }

    override fun close() = server.stop(0)

    companion object {
        const val TOKEN = "github-token"
        const val ISSUE_URL = "https://github.com/octo/sample/issues"
        const val PR_URL = "https://github.com/octo/sample/pull"
    }
}
