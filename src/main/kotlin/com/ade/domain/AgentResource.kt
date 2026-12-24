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
) {
    init {
        require(name.isNotBlank() && name.length <= 100) { "ade.resources의 name은 1자부터 100자까지입니다." }
        require(concurrency > 0) { "자원 ${name}의 concurrency는 0보다 커야 합니다." }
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

    companion object {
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

    // 그 에이전트가 쓸 자원. 쓸 수 없는 자원이면 이유를 담아 IllegalArgumentException을 던진다.
    fun get(agent: AgentProfile): AgentResource {
        val resource: AgentResource = requireNotNull(all.find { it.name == agent.resourceName }) {
            "에이전트 ${agent.name}의 자원 ${agent.resourceName}이 ade.resources에 없습니다."
        }
        require(resource.type in agent.executor.resourceTypes) {
            "에이전트 ${agent.name}의 실행기 ${agent.executor}는 자원 ${resource.name}(${resource.type})을 쓸 수 없습니다."
        }
        val reservation: BigDecimal? = resource.reservationFor(agent)
        require(reservation == null || reservation <= resource.budgetUsd) {
            "자원 ${resource.name}의 budget-usd가 에이전트 ${agent.name}을 한 번 실행할 때 예약하는 금액(${reservation?.stripTrailingZeros()?.toPlainString()})보다 작습니다."
        }
        return resource
    }
}

// 자원의 인증 정보. 구독이면 token, API key면 key다. DB와 로그에 남기지 않는다.
class ResourceCredentials(
    private val byName: Map<String, String>,
) {
    init {
        byName.forEach { (name, value) -> require(value.isNotBlank()) { "자원 ${name}의 credential이 비어 있습니다." } }
    }

    val all: Collection<String> get() = byName.values

    fun get(resource: AgentResource): String = byName.getValue(resource.name)
}

// 자원 하나를 지금까지 얼마나 썼는지.
class ResourceUsage(
    // 실행 중인 시도의 수.
    val running: Int,
    // 실행 중인 시도가 예약한 금액의 합.
    val reservedUsd: BigDecimal,
    // 끝난 시도가 쓴 것으로 적은 금액의 합.
    val chargedUsd: BigDecimal,
)

// 마지막으로 읽은 한도.
class LastQuota(
    val quota: QuotaUsage,
    // 읽은 시도가 끝난 시각.
    val readAt: Instant,
)

class ResourceState(
    val resource: AgentResource,
    val usage: ResourceUsage,
    val quotas: List<LastQuota>,
)
