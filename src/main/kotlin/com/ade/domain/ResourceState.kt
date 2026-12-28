package com.ade.domain

import java.math.BigDecimal
import java.time.Duration
import java.time.Instant

// 자원 하나의 지금 상태.
class ResourceState(
    val resource: AgentResource,
    val usage: ResourceUsage,
    val quotas: List<LastQuota>,
    // 마지막으로 사용 한도에 걸린 것. 걸린 적이 없으면 없다.
    val lastLimit: LastLimit? = null,
) {
    // 그 에이전트를 지금 실행할 수 없는 이유. 실행할 수 있으면 null이다. 이유가 여럿이면 오래 가는 것을 먼저 본다.
    fun findObstacle(agent: AgentProfile, now: Instant): UnavailableResource? = when {
        !affords(agent) -> UnavailableResource(resource, if (canAfford(agent)) UnavailableReason.RESERVED else UnavailableReason.BUDGET)
        else -> findPause(now) ?: UnavailableResource(resource, UnavailableReason.CONCURRENCY).takeIf { usage.running >= resource.concurrency }
    }

    // 남은 예산으로 그 에이전트를 한 번 실행할 수 있는지. 예산이 없는 자원이면 늘 그렇다.
    fun affords(agent: AgentProfile): Boolean = affords(agent, usage.reservedUsd + usage.chargedUsd)

    // 돌고 있는 실행이 맡아 둔 금액이 모두 돌아온다면 한 번 실행할 수 있는지. 아니면 다 쓴 것이라 기다려도 풀리지 않는다.
    fun canAfford(agent: AgentProfile): Boolean = affords(agent, usage.chargedUsd)

    private fun affords(agent: AgentProfile, usedUsd: BigDecimal): Boolean {
        val budget: BigDecimal = resource.budgetUsd ?: return true
        return usedUsd + checkNotNull(resource.reservationFor(agent)) <= budget
    }

    // 한도 때문에 쉬는 중이면 그 이유와 다시 쓸 때. 예산은 보지 않는다.
    fun findPause(now: Instant): UnavailableResource? {
        val limited: Boolean = lastLimit != null && lastLimit.expectedReset > now
        val until: Instant = (quotas.filter { it.exceeds(resource.maxUtilization) }.map { it.expectedReset } + listOfNotNull(lastLimit?.expectedReset))
            .maxOrNull()?.takeIf { it > now } ?: return null
        return UnavailableResource(resource, if (limited) UnavailableReason.LIMIT else UnavailableReason.QUOTA, until)
    }
}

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
    LIMIT("사용 한도에 걸려 초기화를 기다립니다"),
    QUOTA("한도를 거의 다 써 초기화를 기다립니다"),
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
