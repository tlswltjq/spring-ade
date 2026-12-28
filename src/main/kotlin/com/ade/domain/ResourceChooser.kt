package com.ade.domain

import java.math.BigDecimal
import java.time.Duration
import java.time.Instant
import org.springframework.stereotype.Component

// 에이전트의 자원 선택 방식대로 실행에 쓸 자원을 고른다. 받은 값만 보고 정한다. DB나 시계를 읽지 않는다.
@Component
class ResourceChooser {
    // candidates는 에이전트가 쓸 수 있는 자원(AgentResources.candidates)의 지금 상태다. 순서도 그대로다.
    fun choose(agent: AgentProfile, candidates: List<ResourceState>, now: Instant): ResourceChoice {
        val unavailable: MutableList<UnavailableResource> = mutableListOf()
        for (state: ResourceState in sort(agent.selection.mode, candidates, now)) {
            val reason: UnavailableResource = findReason(state, agent, now) ?: return ResourceChoice(state.resource, unavailable)
            unavailable += reason
        }
        return ResourceChoice(null, unavailable)
    }

    private fun sort(mode: SelectionMode, candidates: List<ResourceState>, now: Instant): List<ResourceState> = when (mode) {
        SelectionMode.FIXED, SelectionMode.ORDERED -> candidates
        // 구독은 이미 낸 돈이고, 쓰지 못한 한도는 초기화되거나 기간이 끝나면 사라진다. 먼저 사라질 것부터 쓴다. 같으면 설정에 적은 순서다.
        // 언제 초기화될지 모르는 구독은 한 번 써야 알 수 있어 가장 먼저 쓴다.
        SelectionMode.AUTOMATIC -> candidates.sortedWith(
            compareBy<ResourceState> { it.resource.type.billing != BillingType.SUBSCRIPTION }.thenBy { !it.needsFirstUse(now) }.thenBy(nullsLast()) { it.nextLoss(now) },
        )
    }

    // 지금 쓸 수 없는 이유. 쓸 수 있으면 null이다. 이유가 여럿이면 오래 가는 것을 먼저 본다.
    private fun findReason(state: ResourceState, agent: AgentProfile, now: Instant): UnavailableResource? {
        val resource: AgentResource = state.resource
        if (!resource.lasts(now, agent.timeLimit)) return UnavailableResource(resource, UnavailableReason.LAST_DAY)
        if (!state.affords(agent)) return UnavailableResource(resource, if (state.canAfford(agent)) UnavailableReason.RESERVED else UnavailableReason.BUDGET)
        state.findPause(now)?.let { return it }
        if (state.usage.running >= resource.concurrency) return UnavailableResource(resource, UnavailableReason.CONCURRENCY)
        return null
    }
}

// 고른 결과.
class ResourceChoice(
    // 지금 쓸 수 있는 자원이 없으면 null이다.
    val resource: AgentResource?,
    // 고른 자원보다 먼저 보았지만 쓸 수 없던 자원. 고르지 못했으면 후보 전부다.
    val unavailable: List<UnavailableResource>,
)

class UnavailableResource(
    val resource: AgentResource,
    val reason: UnavailableReason,
    // 다시 쓸 수 있을 것으로 보는 시각. 알 수 없으면 없다.
    val until: Instant? = null,
)

enum class UnavailableReason(
    val description: String,
) {
    CONCURRENCY("동시에 실행할 수 있는 만큼 실행 중입니다"),
    BUDGET("남은 예산이 한 번 실행할 만큼 안 됩니다"),

    // 돌고 있는 실행이 맡아 둔 금액 때문에 모자란다. 그 실행이 끝나면 쓰지 않은 만큼 돌아온다.
    RESERVED("다른 실행이 맡아 둔 금액이 돌아와야 한 번 실행할 만큼 남습니다"),
    LAST_DAY("마지막 날이 끝나기 전에 제한 시간만큼 실행할 수 없습니다"),
    LIMIT("사용 한도에 걸려 초기화를 기다립니다"),
    QUOTA("한도를 거의 다 써 초기화를 기다립니다"),
}

// 자원 하나의 지금 상태.
class ResourceState(
    val resource: AgentResource,
    val usage: ResourceUsage,
    val quotas: List<LastQuota>,
    // 마지막으로 사용 한도에 걸린 것. 걸린 적이 없으면 없다.
    val lastLimit: LastLimit? = null,
) {
    // 남은 예산으로 그 에이전트를 한 번 실행할 수 있는지. 예산이 없는 자원이면 늘 그렇다.
    fun affords(agent: AgentProfile): Boolean = affords(agent, usage.reservedUsd + usage.chargedUsd)

    // 돌고 있는 실행이 맡아 둔 금액이 모두 돌아온다면 한 번 실행할 수 있는지. 아니면 다 쓴 것이라 기다려도 풀리지 않는다.
    fun canAfford(agent: AgentProfile): Boolean = affords(agent, usage.chargedUsd)

    private fun affords(agent: AgentProfile, usedUsd: BigDecimal): Boolean {
        val budget: BigDecimal = resource.budgetUsd ?: return true
        return usedUsd + checkNotNull(resource.reservationFor(agent)) <= budget
    }

    // 한도 때문에 쉬는 중이면 그 이유와 다시 쓸 때. 기간이나 예산은 보지 않는다.
    fun findPause(now: Instant): UnavailableResource? {
        val limited: Boolean = lastLimit != null && lastLimit.expectedReset > now
        val until: Instant = (quotas.filter { it.exceeds(resource.maxUtilization) }.map { it.expectedReset } + listOfNotNull(lastLimit?.expectedReset))
            .maxOrNull()?.takeIf { it > now } ?: return null
        return UnavailableResource(resource, if (limited) UnavailableReason.LIMIT else UnavailableReason.QUOTA, until)
    }

    // 남은 한도가 처음으로 사라지는 시각. 한도가 초기화되거나 쓸 수 있는 기간이 끝날 때다. 모르면 없다.
    fun nextLoss(now: Instant): Instant? = (resets(now) + listOfNotNull(resource.expiresAt).filter { it > now }).minOrNull()

    // 한도가 언제 초기화될지 모르는 구독인지. 아직 쓰지 않았거나, 초기화된 뒤로 쓰지 않았다.
    fun needsFirstUse(now: Instant): Boolean = resource.type.billing == BillingType.SUBSCRIPTION && resets(now).isEmpty()

    // 방금 쓴 구독은 5시간 한도의 초기화가 늘 가장 가깝다. 그것까지 보면 쓰던 구독만 계속 뽑혀, 7일 한도가 곧 사라질 구독을 놓친다.
    private fun resets(now: Instant): List<Instant> = quotas.filter { it.quota.window != FIVE_HOURS }.mapNotNull { it.quota.resetsAt }.filter { it > now }

    companion object {
        private const val FIVE_HOURS = "five_hour"
    }
}

// 마지막으로 읽은 한도.
class LastQuota(
    val quota: QuotaUsage,
    // 읽은 시도가 끝난 시각.
    val readAt: Instant,
) {
    // 초기화될 시각. 읽지 못했으면 한 시간 뒤로 본다.
    val expectedReset: Instant get() = quota.resetsAt ?: readAt.plus(UNKNOWN_RESET)

    fun exceeds(maxUtilization: Double): Boolean = (quota.lastUtilization?.toDouble() ?: 0.0) > maxUtilization
}

// 자원의 사용 한도에 걸린 시도.
class LastLimit(
    // 그 시도가 끝난 시각.
    val hitAt: Instant,
    // 걸린 한도의 초기화 시각. 읽지 못했으면 없다.
    private val resetsAt: Instant?,
) {
    // 초기화될 시각. 읽지 못했거나 이미 지난 값이면 한 시간 뒤로 본다. 걸린 자원으로 곧바로 다시 실행하기를 되풀이하지 않는다.
    val expectedReset: Instant get() = resetsAt?.takeIf { it > hitAt } ?: hitAt.plus(UNKNOWN_RESET)
}

// 초기화 시각을 모를 때 기다리는 시간.
private val UNKNOWN_RESET: Duration = Duration.ofHours(1)
