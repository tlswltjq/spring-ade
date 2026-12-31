package com.ade.domain

import java.math.BigDecimal
import java.math.RoundingMode
import java.nio.file.Path
import java.util.Base64
import java.util.HexFormat

// agent를 실행할 때 쓰는 구독이나 API key 하나. 설정 ade.resources에서 만든다(AdeConfiguration). 인증 정보는 ResourceCredentials에 따로 둔다.
class AgentResource(
    val name: String,
    val type: ResourceType,
    // 이 자원으로 동시에 실행할 수 있는 시도의 수.
    val concurrency: Int,
    // 이 자원으로 쓸 수 있는 추정 비용의 합. API key에만 있다.
    val budgetUsd: BigDecimal?,
    // 마지막으로 읽은 사용률이 이보다 크면, 그 한도가 초기화될 때까지 새로 시작하지 않는다. 1이면 다 쓴 것이다.
    val maxUtilization: Double = DEFAULT_MAX_UTILIZATION,
) {
    init {
        require(name.isNotBlank() && name.length <= 100) { "ade.resources의 name은 1자부터 100자까지입니다." }
        require(concurrency > 0) { "자원 ${name}의 concurrency는 0보다 커야 합니다." }
        require(maxUtilization > 0 && maxUtilization <= 1) { "자원 ${name}의 max-utilization은 0보다 크고 1보다 크지 않아야 합니다." }
        when (type.billing) {
            // 구독의 한도는 사람 한 명이 쓰는 것을 기준으로 정해져 있다.
            BillingType.SUBSCRIPTION -> {
                require(concurrency == 1) { "자원 ${name}: 구독의 concurrency는 1이어야 합니다." }
                require(budgetUsd == null) { "자원 ${name}: 구독에는 budget-usd를 적지 않습니다." }
            }
            BillingType.API_KEY -> require(budgetUsd != null && budgetUsd.signum() > 0) { "자원 ${name}: API key에는 0보다 큰 budget-usd를 적어야 합니다." }
        }
    }

    // 그 에이전트를 한 번 실행할 때 예약할 금액. 예산이 없는 자원이면 없다.
    // CLI는 금액 상한을 넘긴 것을 본 뒤에 멈춘다. 그래서 상한보다 많이 잡는다.
    fun reservationFor(agent: AgentProfile): BigDecimal? =
        budgetUsd?.let { (agent.budgetUsd * RESERVATION_RATIO).setScale(USD_SCALE, RoundingMode.UP) }

    // 아무것도 쓰지 않았을 때 그 에이전트를 한 번은 실행할 수 있는지.
    fun affords(agent: AgentProfile): Boolean = budgetUsd == null || checkNotNull(reservationFor(agent)) <= budgetUsd

    companion object {
        const val DEFAULT_MAX_UTILIZATION = 0.9

        private val RESERVATION_RATIO = BigDecimal("1.2")

        // DB의 금액 column과 같다.
        private const val USD_SCALE = 6
    }
}

// 자원의 종류. provider는 자원을 파는 회사다.
enum class ResourceType(
    val provider: String,
    val billing: BillingType,
) {
    CLAUDE_SUBSCRIPTION("Anthropic", BillingType.SUBSCRIPTION),
    ANTHROPIC_API_KEY("Anthropic", BillingType.API_KEY),

    // 서버에서 Codex CLI로 로그인한 ChatGPT 구독. 인증 정보는 설정에 적지 않고 로그인 폴더에 있다(CodexLogins).
    CODEX_SUBSCRIPTION("OpenAI", BillingType.SUBSCRIPTION),
    OPENAI_API_KEY("OpenAI", BillingType.API_KEY),
}

// 비용을 내는 방식.
enum class BillingType {
    SUBSCRIPTION,
    API_KEY,
}

// 등록한 자원 전부. 종류마다 하나까지라, 실행기가 정해지면 쓸 자원도 정해진다.
class AgentResources(
    val all: List<AgentResource>,
) {
    init {
        all.groupBy { it.name }.values.firstOrNull { it.size > 1 }?.let {
            throw IllegalArgumentException("ade.resources에 같은 name이 둘 이상 있습니다: ${it.first().name}")
        }
        all.groupBy { it.type }.values.firstOrNull { it.size > 1 }?.let { same ->
            throw IllegalArgumentException("같은 type의 자원은 하나만 등록할 수 있습니다: ${same.joinToString { it.name }}")
        }
    }

    // 그 실행기가 쓰는 자원. 등록하지 않았으면 없다.
    fun find(executor: AgentExecutor): AgentResource? = executor.resourceTypes.firstNotNullOfOrNull { type -> all.find { it.type == type } }

    // 그 에이전트가 쓰는 자원. 없거나 한 번도 실행할 수 없으면 AgentRejectedException이다.
    fun findFor(agent: AgentProfile): AgentResource {
        val resource: AgentResource = find(agent.executor) ?: throw AgentRejectedException(AgentRejection.RESOURCE_NOT_REGISTERED)
        if (!resource.affords(agent)) throw AgentRejectedException(AgentRejection.RESOURCE_BUDGET_TOO_SMALL)
        return resource
    }

    // 에이전트마다 쓰는 자원. 자원의 설정이 맞지 않는 에이전트는 빠진다. 모두 그러면 AgentRejectedException이다. agents는 비어 있지 않아야 한다.
    fun findForEach(agents: List<RegisteredAgent>): Map<RegisteredAgent, AgentResource> {
        var rejected: AgentRejectedException? = null
        val found: MutableMap<RegisteredAgent, AgentResource> = linkedMapOf()
        for (agent: RegisteredAgent in agents) {
            try {
                found[agent] = findFor(agent.profile)
            } catch (e: AgentRejectedException) {
                rejected = rejected ?: e
            }
        }
        return found.ifEmpty { throw checkNotNull(rejected) }
    }
}

// 서버에서 로그인해 쓰는 자원(CODEX_SUBSCRIPTION)의 설정.
class CodexLoginSettings(
    // 자원의 이름과 로그인 폴더. `codex login`이 만든 auth.json이 그 안에 있다.
    val directories: Map<String, Path>,
    // 로그인을 갱신할 때 띄우는 image. Codex CLI가 들어 있다.
    val image: String,
)

// 설정에 적지 않고 쓰는 동안 바뀌는 인증 정보(Codex 로그인의 token). 글에서 가릴 때 본다.
fun interface RotatingSecrets {
    // 지금까지 읽은 값 전부.
    fun find(): List<String>
}

// 자원의 인증 정보. 구독이면 token, API key면 key다. DB와 로그에 남기지 않는다.
class ResourceCredentials(
    private val byName: Map<String, String>,
    // 부를 때마다 지금의 값을 돌려준다.
    private val rotating: RotatingSecrets = RotatingSecrets { emptyList() },
) {
    init {
        byName.forEach { (name, value) ->
            require(value.isNotBlank()) { "자원 ${name}의 credential이 비어 있습니다." }
            require(isHeaderValue(value)) { "자원 ${name}의 credential에 빈칸, 줄바꿈이나 쓸 수 없는 글자가 있습니다." }
        }
    }

    private val fixedTraces: List<String> = findTraces(byName.values)

    // 마지막으로 읽은 바뀌는 인증 정보와, 거기서 찾을 것.
    @Volatile
    private var rotatingTraces: Pair<List<String>, List<String>> = emptyList<String>() to emptyList()

    // 글에서 찾을 것.
    private val traces: List<String>
        get() {
            val current: List<String> = rotating.find()
            if (current.isEmpty()) return fixedTraces
            var known: Pair<List<String>, List<String>> = rotatingTraces
            if (known.first != current) {
                known = current to findTraces(byName.values + current)
                rotatingTraces = known
            }
            return known.second
        }

    // 저장하거나 보여 줄 글에 섞인 인증 정보를 가린다. base64나 16진수로 바꿔 적은 것과, 줄을 바꾸거나 잘려 일부만 있는 것도 가린다.
    // 실수로 섞이는 것을 막는다. agent가 숨기려고 다르게 바꾼 것까지 찾지는 못한다.
    fun mask(text: String): String = traces.fold(text) { masked, trace -> masked.replace(trace, "***") }

    // 가릴 것이 있는지.
    fun isIn(text: String): Boolean = traces.any { it in text }

    // 설정에 적은 인증 정보. 로그인 폴더를 쓰는 자원(CODEX_SUBSCRIPTION)에는 없다.
    fun get(resource: AgentResource): String = byName.getValue(resource.name)

    companion object {
        // 조각의 길이. 인증 정보의 앞부분은 종류마다 같으므로(sk-ant-oat01-), 그것만으로는 채울 수 없게 길게 잡는다.
        private const val PIECE = 24

        // 이 값들이 섞인 글에서 찾을 것. 긴 것을 먼저 둔다. 앞에서부터 가리면 조각은 잘린 것에만 쓰인다.
        fun findTraces(credentials: Collection<String>): List<String> = credentials.flatMap { traces(it) }.distinct().sortedByDescending { it.length }

        private fun traces(credential: String): List<String> {
            if (credential.length < PIECE) return listOf(credential)
            val hex: String = HexFormat.of().formatHex(credential.toByteArray())
            return texts(credential).flatMap { listOf(it) + pieces(it) } +
                // 16진수의 첫 조각은 종류를 알리는 앞부분이 거의 다라 뺀다.
                listOf(hex, hex.uppercase()).flatMap { listOf(it) + pieces(it).drop(1) }
        }

        private fun pieces(form: String): List<String> = form.chunked(PIECE).filter { it.length == PIECE }

        // 그대로 적은 것과 base64로 적은 것.
        private fun texts(credential: String): List<String> {
            val bytes: ByteArray = credential.toByteArray()
            // base64는 3 byte씩 바꾼다. 앞에 다른 글이 있으면("이름:token") 어디서 끊기는지가 달라지므로 셋을 모두 만든다. 앞뒤의 글자에 따라 달라지는 끝은 뺀다.
            val base64: List<String> = (0..2).map { before ->
                val encoded: String = Base64.getEncoder().withoutPadding().encodeToString(ByteArray(before) + bytes)
                encoded.substring((before * 8 + 5) / 6, (before + bytes.size) * 8 / 6)
            }
            return listOf(credential) + base64 + base64.map { it.replace('+', '-').replace('/', '_') }
        }
    }
}

// 자원 하나를 지금까지 얼마나 썼는지.
class ResourceUsage(
    // 실행 중인 시도와 분석의 수.
    val running: Int,
    // 실행 중인 시도와 분석이 예약한 금액의 합.
    val reservedUsd: BigDecimal,
    // 끝난 시도와 분석이 쓴 것으로 적은 금액의 합.
    val chargedUsd: BigDecimal,
    val triageLimitUntil: java.time.Instant? = null,
)
