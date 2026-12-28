package com.ade.storage

import com.ade.domain.AnthropicConnection
import com.ade.domain.ConversationSetup
import com.ade.domain.ModelBusyException
import com.ade.domain.ModelCallException
import com.ade.domain.ModelConversation
import com.ade.domain.ModelReply
import com.ade.domain.Picture
import com.ade.domain.PictureType
import com.ade.domain.ReplyEnding
import com.ade.domain.ResourceCredentials
import com.ade.domain.ResourceType
import com.ade.domain.ToolResult
import com.ade.domain.ToolSpec
import com.ade.storage.FakeAnthropic.Companion.failure
import com.ade.storage.FakeAnthropic.Companion.message
import com.ade.storage.FakeAnthropic.Companion.toolUse
import com.ade.testResource
import java.time.Duration
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper

// Spring AI가 실제로 보내는 요청과 답을 읽는 것을 가짜 API로 확인한다.
class SpringAiConversationsTest {
    private val api = FakeAnthropic()
    private val conversations = SpringAiConversations(
        AnthropicConnection(api.url),
        ResourceCredentials(mapOf("resource" to "api-key")), JsonMapper.builder().build(),
    )

    @AfterEach
    fun stop() = api.close()

    private fun open(pictures: List<Picture> = emptyList()): ModelConversation {
        val tool = ToolSpec("read_file", "파일을 읽는다", """{"type":"object","properties":{"path":{"type":"string"}},"required":["path"],"additionalProperties":false}""")
        return conversations.open(ConversationSetup(testResource(ResourceType.ANTHROPIC_API_KEY), "claude-opus-5-6", "지시", "이슈", listOf(tool), maxOutputTokens = 1000, pictures))
    }

    @Test
    @DisplayName("도구 호출과 쓴 token을 읽고, 다음 요청에 모델의 답을 받은 그대로, 도구의 결과를 한 메시지로 돌려준다")
    fun continuesConversation() {
        // 생각한 내용은 비어 있고 서명만 온다. 이 모델의 기본값이다.
        val answer = arrayOf(
            mapOf("type" to "thinking", "thinking" to "", "signature" to "서명"), mapOf("type" to "text", "text" to "읽어 본다"),
            toolUse("t1", "read_file", mapOf("path" to "가.kt")), toolUse("t2", "read_file", mapOf("path" to "나.kt")),
        )
        api.behavior = { if (it["messages"].size() == 1) message("tool_use", *answer) else message("end_turn", mapOf("type" to "text", "text" to "끝")) }

        open().use { conversation ->
            val first: ModelReply = conversation.send(emptyList(), TIMEOUT)
            assertEquals(ReplyEnding.TOOL_CALLS, first.ending)
            assertEquals(listOf("t1 read_file {\"path\":\"가.kt\"}", "t2 read_file {\"path\":\"나.kt\"}"), first.toolCalls.map { "${it.id} ${it.name} ${it.arguments}" })
            with(checkNotNull(first.usage)) { assertEquals(listOf(100L, 10L, 1000L, 200L), listOf(inputTokens, outputTokens, cacheReadTokens, cacheWriteTokens)) }

            val second: ModelReply = conversation.send(first.toolCalls.map { ToolResult(it, "${it.id}의 내용") }, TIMEOUT)
            assertEquals(ReplyEnding.FINISHED, second.ending)
        }

        val (first: JsonNode, second: JsonNode) = api.requests
        assertEquals(listOf<String?>("Bearer api-key", "Bearer api-key"), api.keys)
        assertEquals("claude-opus-5-6", first["model"].asString())
        assertEquals("""{"path":{"type":"string"}}""", first["tools"][0]["input_schema"]["properties"].toString())
        assertFalse(first["tools"][0]["input_schema"]["additionalProperties"].asBoolean())
        // 이 모델은 생각하기를 끄거나, 도구를 억지로 부르게 하거나, temperature를 정하면 거절한다.
        listOf("thinking", "tool_choice", "temperature", "top_p", "top_k").forEach { assertNull(first.get(it), it) }

        val messages: JsonNode = second["messages"]
        assertEquals(listOf("user", "assistant", "user"), messages.toList().map { it["role"].asString() })
        assertEquals(listOf("thinking", "text", "tool_use", "tool_use"), messages[1]["content"].toList().map { it["type"].asString() })
        assertEquals("서명", messages[1]["content"][0]["signature"].asString())
        assertEquals(listOf("t1" to "t1의 내용", "t2" to "t2의 내용"), messages[2]["content"].toList().map { it["tool_use_id"].asString() to it["content"].asString() })
        // 마지막 도구의 결과까지 cache에 남긴다.
        assertEquals("ephemeral", messages[2]["content"][1]["cache_control"]["type"].asString())
    }

    @Test
    @DisplayName("그림을 첫 메시지에 붙인다. API가 그림 때문에 거절하면 빼고 한 번 더 부르고, 그 뒤로도 붙이지 않는다")
    fun sendsPictures() {
        val pictures: List<Picture> = listOf(Picture(1, PictureType.PNG, byteArrayOf(1, 1, 1)), Picture(2, PictureType.WEBP, byteArrayOf(2, 2, 2)))
        val asks: FakeAnthropic.Answer = message("tool_use", toolUse("t1", "read_file", mapOf("path" to "가.kt")))
        fun picturesOf(request: JsonNode): List<String> = request["messages"][0]["content"].toList().filter { it["type"].asString() == "image" }.map { "${it["source"]["media_type"].asString()} ${it["source"]["data"].asString()}" }

        api.behavior = { asks }
        open(pictures).use { it.send(emptyList(), TIMEOUT) }
        assertEquals(listOf("image/png AQEB", "image/webp AgIC"), picturesOf(api.requests.single()))

        api.requests.clear()
        api.behavior = { if (picturesOf(it).isEmpty()) asks else failure(400, "invalid_request_error") }
        open(pictures).use { conversation ->
            val first: ModelReply = conversation.send(emptyList(), TIMEOUT)
            conversation.send(first.toolCalls.map { ToolResult(it, "내용") }, TIMEOUT)
        }
        assertEquals(listOf(2, 0, 0), api.requests.map { picturesOf(it).size })
        assertTrue("그림은 모델의 API가 받지 않아" in api.requests.last()["messages"][0].toString())

        // 그림이 없으면 다시 부르지 않는다. 그림 때문이 아니면 뺀 것도 거절한다.
        api.requests.clear()
        api.behavior = { failure(400, "invalid_request_error") }
        assertThrows(ModelCallException::class.java) { open().use { it.send(emptyList(), TIMEOUT) } }
        assertThrows(ModelCallException::class.java) { open(pictures).use { it.send(emptyList(), TIMEOUT) } }
        assertEquals(3, api.requests.size)
    }

    @Test
    @DisplayName("답이 끝난 모양을 구분한다. 내용이 없는 답이어도 끝난 이유와 쓴 token을 읽는다")
    fun readsEndings() {
        val text = mapOf("type" to "text", "text" to "글")
        val endings: Map<String, ReplyEnding> = mapOf(
            "max_tokens" to ReplyEnding.TRUNCATED, "refusal" to ReplyEnding.REFUSED, "schema_enforcement_failed" to ReplyEnding.OTHER, "pause_turn" to ReplyEnding.OTHER,
        )
        endings.forEach { (stopReason, ending) ->
            api.behavior = { message(stopReason, text) }
            assertEquals(ending, open().use { it.send(emptyList(), TIMEOUT) }.ending, stopReason)
        }
        mapOf("refusal" to ReplyEnding.REFUSED, "end_turn" to ReplyEnding.FINISHED).forEach { (stopReason, ending) ->
            api.behavior = { message(stopReason) }
            val reply: ModelReply = open().use { it.send(emptyList(), TIMEOUT) }
            assertEquals(ending, reply.ending)
            with(checkNotNull(reply.usage)) { assertEquals(listOf(100L, 10L, 1000L, 200L), listOf(inputTokens, outputTokens, cacheReadTokens, cacheWriteTokens)) }
        }
    }

    @Test
    @DisplayName("API의 오류는 이유를 구분하고, API가 보낸 설명은 싣지 않는다. 답이 없을 때만 token을 썼을 수 있다고 본다")
    fun mapsFailures() {
        val reasons: Map<Int, String> = mapOf(401 to "key를 거절", 429 to "사용 한도", 400 to "HTTP 400")
        reasons.forEach { (status, reason) ->
            api.behavior = { failure(status, "error") }
            val e: ModelCallException = assertThrows(ModelCallException::class.java) { open().use { it.send(emptyList(), TIMEOUT) } }
            assertTrue(reason in e.reason, e.reason)
            assertFalse("비밀" in e.reason)
            assertFalse(e.mayHaveUsedTokens)
        }
        api.close()
        assertTrue(assertThrows(ModelCallException::class.java) { open().use { it.send(emptyList(), TIMEOUT) } }.mayHaveUsedTokens)
    }

    @Test
    @DisplayName("API가 바쁘다고 답하면 기다릴 시간과 함께 알리고, 다시 보내면 도구의 결과가 한 번만 들어간 같은 요청이다")
    fun resendsSameRequest() {
        val busy = ArrayDeque(listOf(failure(529, "error"), failure(429, "error", retryAfter = "7"), failure(500, "error", retryAfter = "Wed, 21 Oct 2026 07:28:00 GMT")))
        api.behavior = {
            if (it["messages"].size() == 1) message("tool_use", toolUse("t1", "read_file", mapOf("path" to "가.kt")))
            else busy.removeFirstOrNull() ?: message("end_turn", mapOf("type" to "text", "text" to "끝"))
        }
        open().use { conversation ->
            val results: List<ToolResult> = conversation.send(emptyList(), TIMEOUT).toolCalls.map { ToolResult(it, "내용") }
            val waits: List<Duration?> = List(3) { assertThrows(ModelBusyException::class.java) { conversation.send(results, TIMEOUT) }.also { assertFalse(it.mayHaveUsedTokens) }.retryAfter }
            assertEquals(listOf(null, Duration.ofSeconds(7), null), waits)
            assertEquals(ReplyEnding.FINISHED, conversation.send(results, TIMEOUT).ending)
        }
        assertEquals(5, api.requests.size)
        assertEquals(1, api.requests.drop(1).toSet().size)
        assertEquals(3, api.requests.last()["messages"].size())
    }

    @Test
    @DisplayName("기다려도 같은 오류는 바쁜 것으로 보지 않는다. 답 없이 끊기면 token을 썼을 수 있고, 어느 것도 스스로 다시 보내지 않는다")
    fun sendsOnce() {
        listOf(400, 401, 403).forEach { status ->
            api.requests.clear()
            api.behavior = { failure(status, "error", retryAfter = "1") }
            assertFalse(assertThrows(ModelCallException::class.java) { open().use { it.send(emptyList(), TIMEOUT) } } is ModelBusyException)
            assertEquals(1, api.requests.size)
        }

        // 요청을 다 받은 뒤에 연결을 끊는다.
        api.requests.clear()
        api.behavior = { error("끊는다") }
        assertTrue(assertThrows(ModelCallException::class.java) { open().use { it.send(emptyList(), TIMEOUT) } }.mayHaveUsedTokens)
        assertEquals(1, api.requests.size)

        // 이미 쓰던 연결이 끊기면 HTTP client가 새 연결로 다시 보내려 한다.
        api.requests.clear()
        api.behavior = { if (it["messages"].size() == 1) message("tool_use", toolUse("t1", "read_file", mapOf("path" to "가.kt"))) else error("끊는다") }
        open().use { conversation ->
            val first: ModelReply = conversation.send(emptyList(), TIMEOUT)
            val results: List<ToolResult> = first.toolCalls.map { ToolResult(it, "내용") }
            assertTrue(assertThrows(ModelCallException::class.java) { conversation.send(results, TIMEOUT) }.mayHaveUsedTokens)
        }
        assertEquals(2, api.requests.size)
    }

    @Test
    @DisplayName("주소가 비었거나 틀리면 서버가 뜨지 않는다")
    fun rejectsWrongUrl() {
        listOf("", "api.anthropic.com", "https://", "ftp://host").forEach { assertThrows(IllegalArgumentException::class.java, { AnthropicConnection(it) }, it) }
    }

    @Test
    @DisplayName("답이 늦으면 정한 시간에 그만두고, 서버가 멈추는 중이면 InterruptedException을 던진다")
    fun stopsWaiting() {
        api.behavior = {
            Thread.sleep(10_000)
            message("end_turn")
        }
        val startedAt: Long = System.nanoTime()
        val e: ModelCallException = assertThrows(ModelCallException::class.java) { open().use { it.send(emptyList(), Duration.ofMillis(300)) } }
        assertTrue(e.mayHaveUsedTokens)
        Thread.currentThread().interrupt()
        assertThrows(InterruptedException::class.java) { open().use { it.send(emptyList(), TIMEOUT) } }
        assertTrue(Duration.ofNanos(System.nanoTime() - startedAt) < Duration.ofSeconds(5))
    }

    companion object {
        private val TIMEOUT: Duration = Duration.ofSeconds(20)
    }
}
