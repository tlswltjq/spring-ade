package com.ade.domain

import java.math.BigDecimal
import java.math.RoundingMode
import java.time.Duration
import java.time.Instant

// agent를 실행할 때 쓰는 구독이나 API key 하나. 설정 ade.resources에서 만든다(AdeConfiguration). 인증 정보는 ResourceCredentials에 따로 둔다.
class AgentResource(
    val name: String,
    val type: ResourceType,
    // 이 자원으로 동시에 실행할 수 있는 시도의 수.
    val concurrency: Int,
    // 이때부터 쓸 수 없다. 끝나는 날이 없으면 없다.
    val expiresAt: Instant?,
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

    // 지금 시작해 시간 상한까지 실행해도 쓸 수 있는 기간 안에 끝나는지.
    fun lasts(now: Instant, timeLimit: Duration): Boolean = expiresAt == null || !now.plus(timeLimit).isAfter(expiresAt)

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
    OPENAI_API_KEY("OpenAI", BillingType.API_KEY),
}

// 비용을 내는 방식.
enum class BillingType {
    SUBSCRIPTION,
    API_KEY,
}

// 등록한 자원 전부.
class AgentResources(
    val all: List<AgentResource>,
) {
    init {
        all.groupBy { it.name }.values.firstOrNull { it.size > 1 }?.let {
            throw IllegalArgumentException("ade.resources에 같은 name이 둘 이상 있습니다: ${it.first().name}")
        }
        // 계정을 여러 개 써서 구독의 한도를 늘리지 않는다.
        all.filter { it.type.billing == BillingType.SUBSCRIPTION }.groupBy { it.type.provider }.values.firstOrNull { it.size > 1 }?.let { same ->
            throw IllegalArgumentException("같은 회사의 구독은 하나만 등록할 수 있습니다: ${same.joinToString { it.name }}")
        }
    }

    // 에이전트마다 쓸 수 있는 자원. 자원의 설정이 맞지 않는 에이전트는 빠진다. 모두 그러면 AgentRejectedException이다. agents는 비어 있지 않아야 한다.
    fun candidatesOfEach(agents: List<RegisteredAgent>): Map<RegisteredAgent, List<AgentResource>> {
        var rejected: AgentRejectedException? = null
        val found: MutableMap<RegisteredAgent, List<AgentResource>> = linkedMapOf()
        for (agent: RegisteredAgent in agents) {
            try {
                found[agent] = candidates(agent.profile)
            } catch (e: AgentRejectedException) {
                rejected = rejected ?: e
            }
        }
        return found.ifEmpty { throw checkNotNull(rejected) }
    }

    // 그 에이전트가 쓸 수 있는 자원. 고르는 차례대로다. 하나라도 쓸 수 없으면 AgentRejectedException이다.
    fun candidates(agent: AgentProfile): List<AgentResource> {
        if (agent.selection.mode == SelectionMode.AUTOMATIC) {
            return all.filter { it.type in agent.executor.resourceTypes && it.affords(agent) }
                .ifEmpty { throw AgentRejectedException(AgentRejection.RESOURCE_NOT_REGISTERED) }
        }
        return agent.selection.resources.map { name ->
            val resource: AgentResource = all.find { it.name == name } ?: throw AgentRejectedException(AgentRejection.RESOURCE_NOT_REGISTERED)
            if (resource.type !in agent.executor.resourceTypes) throw AgentRejectedException(AgentRejection.RESOURCE_NOT_SUPPORTED)
            if (!resource.affords(agent)) throw AgentRejectedException(AgentRejection.RESOURCE_BUDGET_TOO_SMALL)
            resource
        }
    }
}

// 자원의 인증 정보. 구독이면 token, API key면 key다. DB와 로그에 남기지 않는다.
class ResourceCredentials(
    private val byName: Map<String, String>,
) {
    init {
        byName.forEach { (name, value) ->
            require(value.isNotBlank()) { "자원 ${name}의 credential이 비어 있습니다." }
            require(isHeaderValue(value)) { "자원 ${name}의 credential에 빈칸, 줄바꿈이나 쓸 수 없는 글자가 있습니다." }
        }
    }

    val all: Collection<String> get() = byName.values

    // 저장하거나 보여 줄 글에 섞인 인증 정보를 가린다.
    fun mask(text: String): String = all.fold(text) { masked, credential -> masked.replace(credential, "***") }

    fun get(resource: AgentResource): String = byName.getValue(resource.name)
}

// 자원 하나를 지금까지 얼마나 썼는지.
class ResourceUsage(
    // 실행 중인 시도와 분석의 수.
    val running: Int,
    // 실행 중인 시도와 분석이 예약한 금액의 합.
    val reservedUsd: BigDecimal,
    // 끝난 시도와 분석이 쓴 것으로 적은 금액의 합.
    val chargedUsd: BigDecimal,
)
