package com.ade.storage

import com.ade.domain.AgentAction
import com.ade.domain.AgentUsage
import com.ade.domain.ModelUsage
import com.ade.domain.QuotaUsage
import java.time.Instant
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import tools.jackson.core.JacksonException
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper

// `claude -p --output-format stream-json`의 출력을 한 줄씩 읽어 필요한 값만 모은다. 한 줄이 JSON 하나다.
// 모르는 종류와 빠진 값은 넘어간다. CLI의 버전에 따라 달라질 수 있고, 그것 때문에 작업이 실패하면 안 된다.
class ClaudeOutput(
    private val jsonMapper: JsonMapper,
    // agent가 도구를 쓸 때마다 부른다.
    private val onAction: (AgentAction) -> Unit = {},
) {
    private val log: Logger = LoggerFactory.getLogger(javaClass)

    // claude가 시작했는지. 모델을 부르기 전에 첫 줄(system)을 낸다.
    var started: Boolean = false
        private set
    var cliVersion: String? = null
        private set
    var result: ClaudeResult? = null
        private set

    // 메시지의 id마다 마지막에 읽은 사용량. 메시지 하나가 여러 줄로 나뉘어 오고, 줄마다 같은 사용량이 붙는다.
    private val messages: MutableMap<String, ModelUsage> = linkedMapOf()
    // 이미 알린 도구 호출의 id. 같은 메시지가 다시 와도 한 번만 센다.
    private val reportedTools: MutableSet<String> = mutableSetOf()
    private val quotaByWindow: MutableMap<String, QuotaUsage> = linkedMapOf()

    val quotas: List<QuotaUsage>
        get() = quotaByWindow.values.toList()

    // result에 모델별 값이 있으면 그것을, 없으면 그때까지 온 메시지의 값을 더해 돌려준다. 실행이 도중에 끊기면 result가 없다.
    val usage: AgentUsage
        get() = result?.usage?.takeIf { it.models.isNotEmpty() || messages.isEmpty() } ?: AgentUsage(sumMessages(), complete = false)

    fun accept(line: String) {
        val event: JsonNode = try {
            jsonMapper.readTree(line)
        } catch (e: JacksonException) {
            log.warn("claude의 출력이 JSON이 아니다: {}", line.take(MAX_LOGGED_LENGTH))
            return
        }
        started = true
        when (event.path("type").asString("")) {
            "system" -> if (event.path("subtype").asString("") == "init") cliVersion = event.text("claude_code_version")
            "assistant" -> readMessage(event.path("message"))
            "rate_limit_event" -> readQuotas(event.path("rate_limit_info"))
            "result" -> result = readResult(event)
        }
    }

    private fun readMessage(message: JsonNode) {
        // result 뒤에 agent가 다시 일하기 시작했다. 앞의 result는 끝난 결과가 아니다.
        result = null
        message.path("content").values().filter { it.text("type") == "tool_use" }.forEach { use ->
            val isNew: Boolean = use.text("id")?.let { reportedTools.add(it) } ?: true
            if (isNew) onAction(claudeActionOf(use))
        }
        val id: String = message.text("id") ?: return
        val usage: JsonNode = message.path("usage")
        // CLI가 스스로 만든 메시지(예: 로그인하지 않았다는 안내)의 model은 <synthetic>이다.
        val model: String = message.text("model")?.takeUnless { it.startsWith("<") } ?: return
        messages[id] = ModelUsage(
            model = model,
            inputTokens = usage.count("input_tokens") ?: 0,
            outputTokens = usage.count("output_tokens") ?: 0,
            cacheReadTokens = usage.count("cache_read_input_tokens") ?: 0,
            cacheWriteTokens = usage.count("cache_creation_input_tokens") ?: 0,
            estimatedCostUsd = null,
        )
    }

    private fun sumMessages(): List<ModelUsage> = messages.values.groupBy { it.model }.map { (model, usages) ->
        ModelUsage(
            model = model,
            inputTokens = usages.sumOf { it.inputTokens },
            outputTokens = usages.sumOf { it.outputTokens },
            cacheReadTokens = usages.sumOf { it.cacheReadTokens },
            cacheWriteTokens = usages.sumOf { it.cacheWriteTokens },
            estimatedCostUsd = null,
        )
    }

    private fun readQuotas(info: JsonNode) {
        // 한도마다의 값(unifiedWindows)은 공개된 형식에 없고, 모델 하나에만 걸린 한도(예: seven_day_opus)는 거기에 없이 대표 한도로만 온다. 둘 다 읽는다.
        val representative: Map<String, JsonNode> = info.text("rateLimitType")?.let { mapOf(it to info) } ?: emptyMap()
        val windows: Map<String, JsonNode> = representative + info.path("unifiedWindows").properties().associate { it.key to it.value }
        // 추가 사용량은 따로 돈을 내는 것이라 구독의 한도가 아니다. 구독의 한도보다 훨씬 늦게 초기화된다.
        windows.filterKeys { it != "overage" }.forEach { (window, value) ->
            val utilization = value.path("utilization").takeIf { it.isNumber }?.decimalValue()
            val previous: QuotaUsage? = quotaByWindow[window]
            quotaByWindow[window] = QuotaUsage(
                window = window,
                firstUtilization = previous?.firstUtilization ?: utilization,
                lastUtilization = utilization ?: previous?.lastUtilization,
                status = value.text("status") ?: previous?.status,
                resetsAt = value.count("resetsAt")?.takeIf { it <= MAX_EPOCH_SECOND }?.let { Instant.ofEpochSecond(it) } ?: previous?.resetsAt,
            )
        }
    }

    private fun readResult(event: JsonNode): ClaudeResult {
        val errors: String = event.path("errors").joinToString("\n") { it.asString("") }
        return ClaudeResult(
            // 값이 없으면 성공으로 보지 않는다.
            isError = event.path("is_error").asBoolean(true),
            subtype = event.text("subtype"),
            text = event.text("result") ?: errors.ifBlank { null },
            // HTTP 429만 보지 않는다. 계정의 한도가 아니라 잠깐의 요청 제한일 때도 429다.
            limitExceeded = event.text("api_error") == "usage_limit_reached",
            deniedTools = event.path("permission_denials").values().map {
                "${it.text("tool_name")}: ${it.path("tool_input").text("command") ?: it.path("tool_input").toString().take(MAX_LOGGED_LENGTH)}"
            },
            usage = event.path("modelUsage").takeIf { it.isObject }?.let { readUsage(it) },
        )
    }

    private fun readUsage(byModel: JsonNode): AgentUsage {
        // 빠진 token 수는 0으로 두고, 일부만 셌다고 표시한다.
        val complete: Boolean = byModel.values().all { usage -> TOKEN_FIELDS.all { usage.count(it) != null } }
        val models: List<ModelUsage> = byModel.properties().map { (model, usage) ->
            val (input, output, cacheRead, cacheWrite) = TOKEN_FIELDS.map { usage.count(it) ?: 0 }
            ModelUsage(model, input, output, cacheRead, cacheWrite, usage.path("costUSD").takeIf { it.isNumber }?.decimalValue())
        }
        return AgentUsage(models, complete)
    }

    // 0 이상의 정수. 없거나 다른 값이면 null이다.
    private fun JsonNode.count(name: String): Long? = path(name).takeIf { it.isIntegralNumber && it.canConvertToLong() }?.asLong()?.takeIf { it >= 0 }

    private fun JsonNode.text(name: String): String? = path(name).takeIf { it.isString }?.asString()

    companion object {
        private const val MAX_LOGGED_LENGTH = 300

        // 9999년의 끝. DB가 저장할 수 있는 마지막 시각이다. 초가 아닌 밀리초로 오면 넘는다.
        private const val MAX_EPOCH_SECOND = 253_402_300_799

        // modelUsage의 이름. 입력, 출력, cache 읽기, cache 쓰기 순서다.
        private val TOKEN_FIELDS = listOf("inputTokens", "outputTokens", "cacheReadInputTokens", "cacheCreationInputTokens")
    }
}

// 마지막 줄(type이 result). 실행이 끝까지 가야 나온다. SIGTERM이나 강제 종료로 끝나면 없다.
class ClaudeResult(
    // 성공은 이 값으로 판단한다. 한도에 걸리면 subtype이 success인데 이 값이 true로 온다.
    val isError: Boolean,
    val subtype: String?,
    // 마지막 응답이나 오류의 설명.
    val text: String?,
    val limitExceeded: Boolean,
    val deniedTools: List<String>,
    // 출력에 없으면 null이다.
    val usage: AgentUsage?,
)
