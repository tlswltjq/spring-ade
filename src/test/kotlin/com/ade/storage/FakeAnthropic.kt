package com.ade.storage

import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper

// 이 컴퓨터에 띄운 가짜 Anthropic API. 받은 요청을 기억하고, 정해 둔 답을 돌려준다.
class FakeAnthropic : AutoCloseable {
    class Answer(val status: Int, val body: Any, val headers: Map<String, String> = emptyMap())

    val requests: MutableList<JsonNode> = CopyOnWriteArrayList()
    val keys: MutableList<String?> = CopyOnWriteArrayList()

    // 요청에 할 답.
    @Volatile
    var behavior: (JsonNode) -> Answer = { error("답을 정하지 않았다") }

    private val json: JsonMapper = JsonMapper.builder().build()
    private val server: HttpServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)

    val url: String = "http://127.0.0.1:${server.address.port}"

    init {
        server.createContext("/v1/messages") { exchange ->
            val request: JsonNode = json.readTree(exchange.requestBody)
            requests.add(request)
            keys += exchange.requestHeaders.getFirst("Authorization")
            val answer: Answer = behavior(request)
            val bytes: ByteArray = json.writeValueAsBytes(answer.body)
            exchange.responseHeaders.add("Content-Type", "application/json")
            answer.headers.forEach { (name, value) -> exchange.responseHeaders.add(name, value) }
            exchange.sendResponseHeaders(answer.status, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        server.executor = Executors.newVirtualThreadPerTaskExecutor()
        server.start()
    }

    override fun close() = server.stop(0)

    companion object {
        // 모델의 답 하나. 입력 100, 출력 10, cache 읽기 1000, 쓰기 200 token을 쓴다.
        fun message(stopReason: String, vararg content: Map<String, Any>) = Answer(
            200,
            mapOf(
                "id" to "msg_1", "type" to "message", "role" to "assistant", "model" to "claude-opus-5-6", "content" to content.toList(),
                "stop_reason" to stopReason, "stop_sequence" to null,
                "usage" to mapOf("input_tokens" to 100, "output_tokens" to 10, "cache_read_input_tokens" to 1000, "cache_creation_input_tokens" to 200),
            ),
        )

        fun toolUse(id: String, name: String, input: Any): Map<String, Any> = mapOf("type" to "tool_use", "id" to id, "name" to name, "input" to input)

        fun failure(status: Int, type: String, retryAfter: String? = null) =
            Answer(status, mapOf("type" to "error", "error" to mapOf("type" to type, "message" to "비밀이 섞일 수 있는 설명")), listOfNotNull(retryAfter?.let { "retry-after" to it }).toMap())
    }
}
