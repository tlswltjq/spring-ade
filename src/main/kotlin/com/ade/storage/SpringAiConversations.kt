package com.ade.storage

import com.ade.ConditionalOnWorker
import com.ade.domain.AnthropicConnection
import com.ade.domain.ConversationSetup
import com.ade.domain.ModelBusyException
import com.ade.domain.ModelCallException
import com.ade.domain.ModelConversation
import com.ade.domain.ModelConversations
import com.ade.domain.ModelReply
import com.ade.domain.ModelUsage
import com.ade.domain.Picture
import com.ade.domain.ReplyEnding
import com.ade.domain.ResourceCredentials
import com.ade.domain.ToolCall
import com.ade.domain.ToolResult
import com.ade.domain.ToolSpec
import com.anthropic.errors.AnthropicServiceException
import com.anthropic.errors.PermissionDeniedException
import com.anthropic.errors.RateLimitException
import com.anthropic.errors.UnauthorizedException
import java.time.Duration
import java.util.concurrent.ExecutionException
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import okhttp3.Interceptor
import okhttp3.MediaType
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.Response
import okio.BufferedSink
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import org.springframework.ai.anthropic.AnthropicCacheOptions
import org.springframework.ai.anthropic.AnthropicCacheStrategy
import org.springframework.ai.anthropic.AnthropicChatModel
import org.springframework.ai.anthropic.AnthropicChatOptions
import org.springframework.ai.chat.messages.AssistantMessage
import org.springframework.ai.chat.messages.Message
import org.springframework.ai.chat.messages.SystemMessage
import org.springframework.ai.chat.messages.ToolResponseMessage
import org.springframework.ai.chat.messages.UserMessage
import org.springframework.ai.chat.metadata.FinishReasonCategory
import org.springframework.ai.chat.metadata.Usage
import org.springframework.ai.chat.model.ChatResponse
import org.springframework.ai.chat.model.Generation
import org.springframework.ai.chat.prompt.Prompt
import org.springframework.ai.content.Media
import org.springframework.ai.tool.ToolCallback
import org.springframework.ai.tool.definition.ToolDefinition
import org.springframework.stereotype.Component
import org.springframework.util.MimeType
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper

// Spring AI로 Anthropic API를 부른다. Spring AI는 이 파일에서만 쓴다.
// 도구를 실행하고 되풀이하는 것은 맡기지 않는다. 그것은 IssueAnalyzer가 한다.
@Component
@ConditionalOnWorker
class SpringAiConversations(
    private val connection: AnthropicConnection,
    private val credentials: ResourceCredentials,
    private val json: JsonMapper,
) : ModelConversations {
    override fun open(setup: ConversationSetup): ModelConversation {
        val options: AnthropicChatOptions = AnthropicChatOptions.builder()
            // 적지 않으면 서버의 환경 변수(ANTHROPIC_BASE_URL, ANTHROPIC_API_KEY)를 쓴다.
            .baseUrl(connection.apiUrl)
            .apiKey(credentials.get(setup.resource))
            .model(setup.model)
            .maxTokens(setup.maxOutputTokens)
            // SDK가 스스로 다시 부르면 답 없이 끊긴 요청이 있었는지 알 수 없다. 그 아래의 HTTP client가 다시 보내는 것은 SendOnce가 막는다.
            .maxRetries(0)
            .toolCallbacks(setup.tools.map { OfferedTool(it) })
            // 부를 때마다 앞의 대화를 모두 다시 보낸다. 앞부분은 싼 cache에서 읽게 한다.
            .cacheOptions(AnthropicCacheOptions.builder().strategy(AnthropicCacheStrategy.CONVERSATION_HISTORY).cacheToolResults(true).build())
            .build()
        val emptyAnswers = EmptyAnswers(json)
        val chatModel: AnthropicChatModel = AnthropicChatModel.builder().options(options)
            .httpClientBuilderCustomizer { it.interceptor(SendOnce()).interceptor(emptyAnswers) }.build()
        return SpringAiConversation(chatModel, emptyAnswers, options, setup)
    }
}

private class SpringAiConversation(
    private val chatModel: AnthropicChatModel,
    private val emptyAnswers: EmptyAnswers,
    private val options: AnthropicChatOptions,
    private val setup: ConversationSetup,
) : ModelConversation {
    private val log: Logger = LoggerFactory.getLogger(javaClass)

    // 뒤에 더하기만 한다. 모델은 자기가 생각한 것(thinking)을 받은 그대로 돌려받지 못하면 요청을 거절한다.
    // 답을 받은 뒤에 더한다. 받지 못해 다시 보낼 때 도구의 결과가 두 번 들어가지 않게 한다.
    private var messages: List<Message> = listOf(SystemMessage(setup.instructions), UserMessage.builder().text(setup.message).media(setup.pictures.map(::toMedia)).build())

    override fun send(results: List<ToolResult>, timeout: Duration): ModelReply {
        var sent: List<Message> =
            if (results.isEmpty()) messages
            else messages + ToolResponseMessage.builder().responses(results.map { ToolResponseMessage.ToolResponse(it.call.id, it.call.name, it.text) }).build()
        val response: ChatResponse = try {
            call(Prompt(sent, options.mutate().timeout(timeout).build()), timeout)
        } catch (e: ModelCallException) {
            if (results.isNotEmpty() || !isRefusedWithPictures(e)) throw e
            log.warn("그림을 빼고 다시 부른다", e)
            sent = listOf(SystemMessage(setup.instructions), UserMessage("${setup.message}\n\n$PICTURES_REFUSED"))
            call(Prompt(sent, options.mutate().timeout(timeout).build()), timeout)
        }
        val generation: Generation = response.result ?: return emptyAnswers.read(options.model)
        val reply: AssistantMessage = generation.output
        messages = sent + reply
        return ModelReply(
            ending = when (generation.metadata.finishReasonCategory) {
                FinishReasonCategory.TOOL_CALL -> ReplyEnding.TOOL_CALLS
                FinishReasonCategory.COMPLETED -> ReplyEnding.FINISHED
                FinishReasonCategory.TRUNCATED -> ReplyEnding.TRUNCATED
                FinishReasonCategory.FILTERED -> ReplyEnding.REFUSED
                else -> ReplyEnding.OTHER
            },
            toolCalls = reply.toolCalls.map { ToolCall(it.id(), it.name(), it.arguments()) },
            usage = toUsage(response.metadata.usage),
        )
    }

    private fun toMedia(picture: Picture): Media = Media.builder().mimeType(MimeType.valueOf(picture.type.mediaType)).data(picture.bytes).build()

    // 파일이 깨졌거나 가로나 세로가 8,000px을 넘는 그림이 하나라도 있으면 API가 요청을 모두 거절한다. 그림 때문에 분석을 못 하게 하지 않는다.
    private fun isRefusedWithPictures(e: ModelCallException): Boolean =
        setup.pictures.isNotEmpty() && (e.cause as? AnthropicServiceException)?.statusCode() in REFUSED

    // 전체 시간을 지키려고 따로 띄워 기다린다.
    private fun call(prompt: Prompt, timeout: Duration): ChatResponse {
        val call = FutureTask { chatModel.call(prompt) }
        val thread: Thread = Thread.ofVirtual().name("anthropic-call").start(call)
        try {
            return call.get(timeout.toMillis(), TimeUnit.MILLISECONDS)
        } catch (e: ExecutionException) {
            throw toCallException(e.cause as? Exception ?: e)
        } catch (e: TimeoutException) {
            throw ModelCallException("모델이 시간 안에 답하지 않았습니다.", mayHaveUsedTokens = true, e)
        } finally {
            // 기다리지 않게 되면 연결을 끊는다. 이미 끝났으면 아무 일도 없다.
            thread.interrupt()
        }
    }

    // API가 오류로 답한 요청에는 token을 받지 않는다. 답이 없으면 알 수 없어 다시 부르게 하지 않는다.
    private fun toCallException(e: Exception): ModelCallException = when (e) {
        is UnauthorizedException, is PermissionDeniedException -> ModelCallException("Anthropic API가 key를 거절했습니다. 자원의 credential을 확인해 주세요.", false, e)
        is RateLimitException -> ModelBusyException("Anthropic API의 사용 한도에 걸렸습니다.", e.retryAfter, e)
        is AnthropicServiceException -> "Anthropic API가 요청을 처리하지 못했습니다(HTTP ${e.statusCode()}).".let {
            // 408은 요청이 늦게 도착한 것이다.
            if (e.statusCode() == 408 || e.statusCode() >= 500) ModelBusyException(it, e.retryAfter, e) else ModelCallException(it, false, e)
        }
        else -> ModelCallException("Anthropic API의 답을 받지 못했습니다.", true, e)
    }

    // 초로 적은 것만 읽는다.
    private val AnthropicServiceException.retryAfter: Duration?
        get() = headers().values("retry-after").firstOrNull()?.toLongOrNull()?.takeIf { it in 1..MAX_RETRY_AFTER_SECONDS }?.let { Duration.ofSeconds(it) }

    // Spring AI의 promptTokens에는 cache를 읽고 쓴 것까지 들어 있다.
    private fun toUsage(usage: Usage): ModelUsage {
        val cacheRead: Long = usage.cacheReadInputTokens ?: 0
        val cacheWrite: Long = usage.cacheWriteInputTokens ?: 0
        return ModelUsage(options.model, usage.promptTokens - cacheRead - cacheWrite, usage.completionTokens.toLong(), cacheRead, cacheWrite, estimatedCostUsd = null)
    }

    override fun close() {
        chatModel.anthropicClient.close()
        chatModel.anthropicClientAsync.close()
    }

    companion object {
        // 이보다 큰 수는 시간으로 읽지 않는다.
        private const val MAX_RETRY_AFTER_SECONDS = 366 * 24 * 3600L

        // 잘못된 요청과 너무 큰 요청.
        private val REFUSED: Set<Int?> = setOf(400, 413)
        private const val PICTURES_REFUSED = "그림은 모델의 API가 받지 않아 하나도 붙이지 못했다. 그림에 무엇이 있는지 짐작하지 않는다."
    }
}

// OkHttp는 요청을 다 보낸 뒤에 연결이 끊겨도 새 연결로 다시 보낸다. 한 번만 보낼 수 있는 본문이라고 알려 막는다.
private class SendOnce : Interceptor {
    override fun intercept(chain: Interceptor.Chain): Response {
        val request: Request = chain.request()
        val body: RequestBody = request.body ?: return chain.proceed(request)
        val once = object : RequestBody() {
            override fun contentType(): MediaType? = body.contentType()

            override fun contentLength(): Long = body.contentLength()

            override fun writeTo(sink: BufferedSink) = body.writeTo(sink)

            override fun isOneShot(): Boolean = true
        }
        return chain.proceed(request.newBuilder().method(request.method, once).build())
    }
}

// 내용이 하나도 없는 답. 모델이 답하기 전에 거절하면 이렇게 온다. Spring AI는 이때 끝난 이유와 쓴 token을 버리므로 받은 것을 직접 읽는다.
private class EmptyAnswers(private val json: JsonMapper) : Interceptor {
    @Volatile
    private var lastBody: String = ""

    override fun intercept(chain: Interceptor.Chain): Response {
        val response: Response = chain.proceed(chain.request())
        lastBody = response.peekBody(MAX_BODY_BYTES).string()
        return response
    }

    fun read(model: String): ModelReply {
        val answer: JsonNode = json.readTree(lastBody)
        val usage: JsonNode? = answer.get("usage")
        fun tokens(name: String): Long = usage?.get(name)?.takeIf { it.isIntegralNumber }?.longValue() ?: 0
        return ModelReply(
            ending = when (answer.get("stop_reason")?.takeIf { it.isString }?.stringValue()) {
                "refusal" -> ReplyEnding.REFUSED
                "end_turn" -> ReplyEnding.FINISHED
                "max_tokens" -> ReplyEnding.TRUNCATED
                else -> ReplyEnding.OTHER
            },
            toolCalls = emptyList(),
            usage = usage?.let {
                ModelUsage(
                    model, tokens("input_tokens"), tokens("output_tokens"), tokens("cache_read_input_tokens"), tokens("cache_creation_input_tokens"),
                    estimatedCostUsd = null,
                )
            },
        )
    }

    companion object {
        // 답 한 번의 길이보다 훨씬 크다.
        private const val MAX_BODY_BYTES = 10 * 1024 * 1024L
    }
}

// 모델에 알려 주기만 하는 도구.
private class OfferedTool(spec: ToolSpec) : ToolCallback {
    private val definition: ToolDefinition = ToolDefinition.builder().name(spec.name).description(spec.description).inputSchema(spec.inputSchema).build()

    override fun getToolDefinition(): ToolDefinition = definition

    override fun call(toolInput: String): String = error("Spring AI는 도구를 실행하지 않는다")
}
