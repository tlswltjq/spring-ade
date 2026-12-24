package com.ade.storage

import com.ade.ConditionalOnWorker
import com.ade.domain.AnthropicConnection
import com.ade.domain.ConversationSetup
import com.ade.domain.ModelCallException
import com.ade.domain.ModelConversation
import com.ade.domain.ModelConversations
import com.ade.domain.ModelReply
import com.ade.domain.ModelUsage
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
import org.springframework.ai.tool.ToolCallback
import org.springframework.ai.tool.definition.ToolDefinition
import org.springframework.stereotype.Component

// Spring AI로 Anthropic API를 부른다. Spring AI는 이 파일에서만 쓴다.
// 도구를 실행하고 되풀이하는 것은 맡기지 않는다. 그것은 IssueAnalyzer가 한다.
@Component
@ConditionalOnWorker
class SpringAiConversations(
    private val connection: AnthropicConnection,
    private val credentials: ResourceCredentials,
) : ModelConversations {
    override fun open(setup: ConversationSetup): ModelConversation {
        val options: AnthropicChatOptions = AnthropicChatOptions.builder()
            // 적지 않으면 서버의 환경 변수(ANTHROPIC_BASE_URL, ANTHROPIC_API_KEY)를 쓴다.
            .baseUrl(connection.apiUrl)
            .apiKey(credentials.get(setup.resource))
            .model(setup.model)
            .maxTokens(MAX_OUTPUT_TOKENS)
            .toolCallbacks(setup.tools.map { OfferedTool(it) })
            // 부를 때마다 앞의 대화를 모두 다시 보낸다. 앞부분은 싼 cache에서 읽게 한다.
            .cacheOptions(AnthropicCacheOptions.builder().strategy(AnthropicCacheStrategy.CONVERSATION_HISTORY).cacheToolResults(true).build())
            .build()
        return SpringAiConversation(AnthropicChatModel.builder().options(options).build(), options, setup)
    }

    companion object {
        // 답 한 번의 길이. 모델이 생각하는 데 쓰는 token도 든다.
        private const val MAX_OUTPUT_TOKENS = 16_000
    }
}

private class SpringAiConversation(
    private val chatModel: AnthropicChatModel,
    private val options: AnthropicChatOptions,
    setup: ConversationSetup,
) : ModelConversation {
    // 뒤에 더하기만 한다. 모델은 자기가 생각한 것(thinking)을 받은 그대로 돌려받지 못하면 요청을 거절한다.
    private val messages: MutableList<Message> = mutableListOf(SystemMessage(setup.instructions), UserMessage(setup.message))

    override fun send(results: List<ToolResult>, timeout: Duration): ModelReply {
        if (results.isNotEmpty()) {
            messages += ToolResponseMessage.builder().responses(results.map { ToolResponseMessage.ToolResponse(it.call.id, it.call.name, it.text) }).build()
        }
        val response: ChatResponse = call(Prompt(messages.toList(), options.mutate().timeout(timeout).build()), timeout)
        // 내용이 하나도 없는 답이면 Spring AI가 끝난 이유와 쓴 token도 버린다.
        val generation: Generation = response.result ?: return ModelReply(ReplyEnding.OTHER, emptyList(), usage = null)
        val reply: AssistantMessage = generation.output
        messages += reply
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

    // SDK는 실패하면 스스로 다시 부르고, 그때마다 timeout을 새로 센다. 전체 시간을 지키려고 따로 띄워 기다린다.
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

    // API가 오류로 답한 요청에는 token을 받지 않는다. 답이 없으면 알 수 없다.
    private fun toCallException(e: Exception): ModelCallException = when (e) {
        is UnauthorizedException, is PermissionDeniedException -> ModelCallException("Anthropic API가 key를 거절했습니다. 자원의 credential을 확인해 주세요.", false, e)
        is RateLimitException -> ModelCallException("Anthropic API의 사용 한도에 걸렸습니다.", false, e)
        is AnthropicServiceException -> ModelCallException("Anthropic API가 요청을 처리하지 못했습니다(HTTP ${e.statusCode()}).", false, e)
        else -> ModelCallException("Anthropic API의 답을 받지 못했습니다.", true, e)
    }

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
}

// 모델에 알려 주기만 하는 도구.
private class OfferedTool(spec: ToolSpec) : ToolCallback {
    private val definition: ToolDefinition = ToolDefinition.builder().name(spec.name).description(spec.description).inputSchema(spec.inputSchema).build()

    override fun getToolDefinition(): ToolDefinition = definition

    override fun call(toolInput: String): String = error("Spring AI는 도구를 실행하지 않는다")
}
