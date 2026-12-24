package com.ade.domain

import java.time.Duration

// 모델과의 대화를 연다. 구현은 storage에 둔다.
interface ModelConversations {
    fun open(setup: ConversationSetup): ModelConversation
}

class ConversationSetup(
    // 대화에 쓸 API key.
    val resource: AgentResource,
    val model: String,
    // 대화 내내 지킬 지시.
    val instructions: String,
    // 첫 메시지.
    val message: String,
    val tools: List<ToolSpec>,
    // 답 한 번의 길이. 모델이 생각하는 데 쓰는 token도 든다.
    val maxOutputTokens: Int,
)

// 대화 하나. 지금까지 주고받은 것을 모두 들고 있다가, 부를 때마다 함께 보낸다.
interface ModelConversation : AutoCloseable {
    // 모델을 한 번 부른다. API가 오류로 답해 다시 부르는 것까지 한 번으로 친다. 앞의 답에 도구 호출이 있었으면 그 결과를 하나도 빠짐없이 넣는다. 처음 부를 때는 비운다.
    // 답을 받지 못하면 ModelCallException이다. timeout을 넘겨도 그렇다. 서버가 멈추는 중이면 InterruptedException이다.
    fun send(results: List<ToolResult>, timeout: Duration): ModelReply

    override fun close()
}

class ToolResult(val call: ToolCall, val text: String)

class ModelReply(
    val ending: ReplyEnding,
    val toolCalls: List<ToolCall>,
    // 이번에 쓴 token. API가 알려 주지 않았으면 없다. 금액은 API가 알려 주지 않으므로 늘 비어 있다.
    val usage: ModelUsage?,
)

// 모델의 답이 끝난 모양.
enum class ReplyEnding {
    // 도구를 불렀다.
    TOOL_CALLS,
    // 할 말을 다 했다.
    FINISHED,
    // 길이의 상한에 걸려 잘렸다. 도구 호출이 있어도 온전하지 않을 수 있다.
    TRUNCATED,
    // 안전 규칙에 따라 답하지 않았다.
    REFUSED,
    // 그 밖의 이유로 멈췄다. 도구 호출이 있어도 쓰지 않는다.
    OTHER,
}

// 모델의 답을 받지 못했다. reason은 분석의 실패 이유로 그대로 보여 준다. key나 요청의 내용을 넣지 않는다.
class ModelCallException(
    val reason: String,
    // token을 썼는지 알 수 없다. 요청은 갔는데 답을 받지 못한 경우다. false면 쓰지 않은 것이 확실하다.
    val mayHaveUsedTokens: Boolean,
    cause: Exception,
) : RuntimeException(reason, cause)
