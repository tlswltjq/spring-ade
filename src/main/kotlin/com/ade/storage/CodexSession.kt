package com.ade.storage

import com.ade.domain.AgentAction
import com.ade.domain.AgentUsage
import com.ade.domain.ModelPrice
import com.ade.domain.ModelUsage
import java.io.IOException
import java.io.OutputStream
import java.math.BigDecimal
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import tools.jackson.core.JacksonException
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper

// `codex app-server`와 주고받는 대화 하나. 한 줄이 JSON 하나다. 연결을 열고, thread를 만들고, prompt로 turn을 하나 시키고, turn이 끝나면 입력을 닫는다.
// 형식: https://learn.chatgpt.com/docs/app-server.md 와 `codex app-server generate-json-schema`
// 모르는 종류와 빠진 값은 넘어간다. 다만 허용 목록을 확인했는지는 분명해야 한다.
class CodexSession(
    output: OutputStream,
    private val jsonMapper: JsonMapper,
    private val model: String,
    private val price: ModelPrice,
    private val budgetUsd: BigDecimal,
    // turn/start의 input. 글과 그림이다.
    private val input: List<Map<String, String>>,
    // 더 실행하면 안 되는 것을 처음 보았을 때 부른다. 부른 쪽이 멈춘다.
    private val onViolation: () -> Unit,
    // agent가 도구를 쓸 때마다 부른다.
    private val onAction: (AgentAction) -> Unit = {},
) {
    private val log: Logger = LoggerFactory.getLogger(javaClass)
    private val writer = output.bufferedWriter()
    private val denied: MutableList<String> = mutableListOf()

    // 허용 목록을 확인하고 통과한 도구 호출의 id.
    private val checkedTools: MutableSet<String> = mutableSetOf()
    private var tokens: JsonNode? = null

    // 응답을 받던 중에 끊겨 다시 부른 적이 있는지. 끊긴 호출의 token은 codex가 알려 주지 않는다.
    private var disconnected: Boolean = false

    @Volatile
    private var turnId: String? = null

    // 출력을 읽는 thread가 바꾼다. 아래의 값은 출력을 다 읽은 뒤에 본다.
    var cliVersion: String? = null
        private set
    @Volatile
    var threadId: String? = null
        private set
    var finalResponse: String? = null
        private set
    var end: CodexEnd? = null
        private set
    var violation: CodexViolation? = null
        private set

    // 모델 API가 요청을 거절한 이유. violation이 REQUEST_REJECTED면 있다.
    var refusal: String? = null
        private set

    // false면 모델을 부르지 않은 것이 확실하다.
    var turnStarted: Boolean = false
        private set
    val deniedTools: List<String> get() = denied

    // 모델을 부르는 중에 멈췄거나 연결이 끊겼으면 그 호출의 token은 알 수 없다. API가 거절한 요청은 token을 쓰지 않는다.
    // 성공했는데 token을 알려 주지 않았으면 쓰지 않은 것이 아니라 모르는 것이다.
    val usage: AgentUsage
        get() = AgentUsage(
            listOfNotNull(tokens?.let { usageOf(it) }),
            complete = !disconnected &&
                (violation == CodexViolation.REQUEST_REJECTED || end?.let { (it.succeeded && hasTokens) || it.limitExceeded || it.rejected } == true),
        )

    private val hasTokens: Boolean get() = listOf("inputTokens", "outputTokens").all { tokens?.path(it)?.isIntegralNumber == true }

    fun open() = request(INITIALIZE, "initialize", mapOf("clientInfo" to mapOf("name" to "ade", "version" to "1")))

    // 하던 일을 멈추게 한다. 멈추면 turn이 끝났다는 알림이 온다. 아직 시작하지 않았으면 false다.
    fun interrupt(): Boolean {
        request(INTERRUPT, "turn/interrupt", mapOf("threadId" to (threadId ?: return false), "turnId" to (turnId ?: return false)))
        return true
    }

    fun accept(line: String) {
        val message: JsonNode = try {
            jsonMapper.readTree(line)
        } catch (e: JacksonException) {
            log.warn("codex의 출력이 JSON이 아니다: {}", line.take(MAX_LOGGED_LENGTH))
            return
        }
        val method: String? = message.text("method")
        when {
            // id가 있으면 답을 기다리는 물음이다. 답하지 않으면 계속 기다린다.
            method != null && message.has("id") -> send(mapOf("id" to message["id"], "error" to mapOf("code" to METHOD_NOT_FOUND, "message" to "답할 사람이 없다")))
            method != null -> readNotification(method, message.path("params"))
            else -> readResponse(message)
        }
    }

    private fun readResponse(message: JsonNode) {
        val id: Int = message.path("id").asInt(0)
        val error: String? = message.path("error").text("message")
        if (error != null) {
            // 멈추라는 요청은 turn이 먼저 끝나면 거절된다.
            if (id != INTERRUPT) finish(CodexEnd(succeeded = false, error = error))
            return
        }
        val result: JsonNode = message.path("result")
        when (id) {
            INITIALIZE -> {
                // 예: ade/0.180.0 (Ubuntu 26.4.0; x86_64) ...
                cliVersion = result.text("userAgent")?.substringAfter("/", "")?.substringBefore(" ")?.ifEmpty { null }
                send(mapOf("method" to "initialized"))
                request(START_THREAD, "thread/start", mapOf("cwd" to AGENT_WORKSPACE, "model" to model, "ephemeral" to true))
            }
            START_THREAD -> {
                threadId = result.path("thread").text("id")
                turnStarted = true
                request(START_TURN, "turn/start", mapOf("threadId" to threadId, "input" to input))
            }
            START_TURN -> turnId = result.path("turn").text("id")
        }
    }

    private fun readNotification(method: String, params: JsonNode) {
        when (method) {
            "hook/completed" -> readHook(params.path("run"))
            "item/started" -> {
                readTool(params.path("item"))
                codexActionOf(params.path("item"))?.let(onAction)
            }
            "item/completed" -> params.path("item").takeIf { it.text("type") == "agentMessage" }?.let { finalResponse = it.text("text") }
            "thread/tokenUsage/updated" -> {
                tokens = params.path("tokenUsage").path("total")
                if (price.costOf(usageOf(params.path("tokenUsage").path("total"))) > budgetUsd) violate(CodexViolation.OVER_BUDGET)
            }
            "error" -> readError(params)
            "turn/completed" -> finish(readEnd(params.path("turn")))
        }
    }

    // hook의 id는 "pre-tool-use:<순서>:<폴더>:<도구 호출의 id>"다.
    private fun readHook(run: JsonNode) {
        if (run.text("eventName") != "preToolUse") return
        when (run.text("status")) {
            "completed" -> run.text("id")?.let { checkedTools += it.substringAfterLast(":") }
            // hook이 적은 글의 첫 줄은 모델에 하는 말이고, 둘째 줄이 도구와 명령이다.
            "blocked" -> denied += run.path("entries").joinToString("\n") { it.text("text").orEmpty() }.substringAfter("\n").take(MAX_LOGGED_LENGTH)
            // 오류가 났거나 시간을 넘겼다. codex는 막지 않고 그대로 실행한다.
            else -> violate(CodexViolation.UNCHECKED_TOOL)
        }
    }

    // hook이 불리지 않았으면 허용 목록이 적용되지 않은 것이다. 예: hook이 없는 image로 실행했다.
    private fun readTool(item: JsonNode) {
        if (item.text("type") in TOOLS && item.text("id") !in checkedTools) violate(CodexViolation.UNCHECKED_TOOL)
    }

    // codex가 다시 시도하면서 알려 주는 오류. key가 틀린 것도 몇 분 동안 다시 시도하므로, 다시 해도 같을 것이면 바로 멈춘다.
    private fun readError(params: JsonNode) {
        if (!params.path("willRetry").asBoolean(false)) return
        val error: JsonNode = params.path("error")
        val status: Int? = httpStatus(error)
        if (status == null) disconnected = true
        if (status !in REJECTIONS) return
        refusal = error.text("additionalDetails") ?: error.text("message")
        violate(CodexViolation.REQUEST_REJECTED)
    }

    // codexErrorInfo는 종류에 따라 이름이거나, 이름이 하나 든 객체다.
    private fun httpStatus(error: JsonNode): Int? =
        error.path("codexErrorInfo").values().firstNotNullOfOrNull { it.path("httpStatusCode").takeIf { status -> status.isIntegralNumber }?.asInt() }

    private fun readEnd(turn: JsonNode): CodexEnd {
        val error: JsonNode = turn.path("error")
        val info: JsonNode = error.path("codexErrorInfo")
        return CodexEnd(
            succeeded = turn.text("status") == "completed",
            error = error.text("message") ?: turn.text("status"),
            limitExceeded = info.isString && info.asString() in LIMITS,
            rejected = httpStatus(error) in 400..499,
        )
    }

    private fun finish(end: CodexEnd) {
        this.end = end
        // 입력을 닫으면 codex가 끝난다.
        write { writer.close() }
    }

    // 먼저 본 것이 이유다. 도구를 확인하지 못한 것은 언제 보았든 앞선다.
    private fun violate(found: CodexViolation) {
        if (violation == null || found == CodexViolation.UNCHECKED_TOOL) violation = found
        onViolation()
    }

    private fun usageOf(total: JsonNode): ModelUsage {
        val cacheRead: Long = total.count("cachedInputTokens")
        val cacheWrite: Long = total.count("cacheWriteInputTokens")
        val counted = ModelUsage(
            model = model,
            // 입력에는 cache에서 읽은 것과 cache에 쓴 것이 들어 있다.
            inputTokens = (total.count("inputTokens") - cacheRead - cacheWrite).coerceAtLeast(0),
            // 출력에는 추론에 쓴 token이 들어 있다.
            outputTokens = total.count("outputTokens"),
            cacheReadTokens = cacheRead,
            cacheWriteTokens = cacheWrite,
            estimatedCostUsd = null,
        )
        return with(counted) { ModelUsage(model, inputTokens, outputTokens, cacheReadTokens, cacheWriteTokens, price.costOf(this)) }
    }

    private fun request(id: Int, method: String, params: Map<String, Any?>) = send(mapOf("id" to id, "method" to method, "params" to params))

    private fun send(message: Map<String, Any?>) = write {
        writer.write(jsonMapper.writeValueAsString(message))
        writer.newLine()
        writer.flush()
    }

    // 출력을 읽는 thread와 멈추게 하는 thread가 함께 쓴다.
    private fun write(action: () -> Unit) = synchronized(writer) {
        try {
            action()
        } catch (e: IOException) {
            // codex가 먼저 끝났다. 결과는 받은 출력으로 정한다.
            log.debug("codex의 입력이 닫혔다", e)
        }
    }

    private fun JsonNode.count(name: String): Long = path(name).takeIf { it.isIntegralNumber && it.canConvertToLong() }?.asLong()?.coerceAtLeast(0) ?: 0

    private fun JsonNode.text(name: String): String? = path(name).takeIf { it.isString }?.asString()

    companion object {
        private const val MAX_LOGGED_LENGTH = 300
        private const val METHOD_NOT_FOUND = -32601

        // 요청의 id. 답에 그대로 돌아온다.
        private const val INITIALIZE = 1
        private const val START_THREAD = 2
        private const val START_TURN = 3
        private const val INTERRUPT = 4

        // 잘못된 요청, 틀린 key, 권한 없음, 없는 모델.
        private val REJECTIONS = setOf(400, 401, 403, 404)

        // 허용 목록을 지켜야 하는 것. 명령과 파일 고치기다.
        private val TOOLS = setOf("commandExecution", "fileChange", "mcpToolCall")

        // 잔액이나 지출 상한. 잠깐의 요청 제한(rateLimitExceeded, HTTP 429)은 계정의 한도가 아니다.
        private val LIMITS = setOf(
            "usageLimitExceeded", "apiKeySpendLimitExceeded", "projectSpendLimitExceeded", "organizationSpendLimitExceeded", "gatewaySpendLimitExceeded",
        )
    }
}

// turn이 끝난 모양.
class CodexEnd(
    val succeeded: Boolean,
    val error: String? = null,
    val limitExceeded: Boolean = false,
    // API가 요청을 받지 않았다. 예: key가 틀렸다.
    val rejected: Boolean = false,
)

// 실행을 멈춰야 하는 이유.
enum class CodexViolation {
    // 허용 목록을 확인하지 않은 채 도구를 썼다.
    UNCHECKED_TOOL,
    // 금액 상한을 넘겼다.
    OVER_BUDGET,
    // 모델 API가 요청을 거절했다. 다시 해도 같다.
    REQUEST_REJECTED,
}
