package com.ade.domain

import com.ade.testAgent
import java.math.BigDecimal
import java.time.Duration
import java.time.Instant
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test

class ResourceStateTest {
    private val now: Instant = Instant.parse("2026-01-10T00:00:00Z")

    @Test
    @DisplayName("예산, 한도, 동시 실행 수 가운데 하나라도 걸리면 쓰지 않는다. 오래 가는 이유를 먼저 적는다")
    fun findsUnavailableReason() {
        // 한 번에 6달러를 예약한다.
        assertEquals("-", find(state(running = 0)))
        assertEquals("CONCURRENCY", find(state(running = 1)))
        assertEquals("-", find(state(ResourceType.ANTHROPIC_API_KEY, spent = "94")))
        assertEquals("BUDGET", find(state(ResourceType.ANTHROPIC_API_KEY, spent = "94.01", running = 1)))
        assertEquals("QUOTA:${hours(5)}", find(state(quotas = listOf(quota(0.95, hours(5))), running = 1)))
        // 맡아 둔 금액이 돌아와도 모자라면 다 쓴 것이다. 기다리라고 하지 않는다.
        assertEquals("-", find(state(ResourceType.ANTHROPIC_API_KEY, spent = "88", reserved = "6")))
        assertEquals("RESERVED", find(state(ResourceType.ANTHROPIC_API_KEY, spent = "94", reserved = "0.01", running = 1)))
        assertEquals("BUDGET", find(state(ResourceType.ANTHROPIC_API_KEY, spent = "94.01", reserved = "3", running = 1)))
    }

    @Test
    @DisplayName("사용률이 기준을 넘은 한도가 있으면 모두 초기화될 때까지 쓰지 않는다. 초기화 시각을 모르면 읽고 한 시간 뒤까지다")
    fun pausesUntilReset() {
        fun findWith(vararg quotas: LastQuota, maxUtilization: Double = 0.9): String =
            find(state(quotas = quotas.toList(), maxUtilization = maxUtilization))

        assertEquals("-", findWith(quota(0.9, hours(1))))
        assertEquals("QUOTA:${hours(1)}", findWith(quota(0.91, hours(1))))
        assertEquals("QUOTA:${hours(9)}", findWith(quota(0.91, hours(1)), quota(0.95, hours(9)), quota(0.5, hours(20))))
        assertEquals("-", findWith(quota(1.0, now)))
        assertEquals("-", findWith(quota(null, hours(1))))
        assertEquals("QUOTA:${now.plusSeconds(1800)}", findWith(quota(0.95, null, readAt = now.minusSeconds(1800))))
        assertEquals("-", findWith(quota(0.95, null, readAt = now.minusSeconds(3600))))
        assertEquals("QUOTA:${hours(1)}", findWith(quota(0.51, hours(1)), maxUtilization = 0.5))
        assertEquals("-", findWith(quota(1.0, hours(1)), maxUtilization = 1.0))
    }

    @Test
    @DisplayName("한도에 걸린 자원은 초기화될 때까지 쓰지 않는다. 초기화 시각을 모르거나 이미 지난 값이면 걸리고 한 시간 뒤까지다")
    fun waitsForLimitReset() {
        fun findWith(hitAt: Instant, resetsAt: Instant?, vararg quotas: LastQuota): String =
            find(state(lastLimit = LastLimit(hitAt, resetsAt), quotas = quotas.toList()))

        assertEquals("LIMIT:${hours(3)}", findWith(hours(-1), hours(3)))
        assertEquals("-", findWith(hours(-5), now))
        assertEquals("LIMIT:${hours(1)}", findWith(now, null))
        assertEquals("LIMIT:${hours(1)}", findWith(now, hours(-2)))
        assertEquals("-", findWith(hours(-1), null))
        // 다른 한도가 더 늦게 초기화되면 그때까지다.
        assertEquals("LIMIT:${hours(9)}", findWith(now, hours(3), quota(0.95, hours(9)), quota(0.5, hours(20))))
        assertEquals("QUOTA:${hours(9)}", findWith(hours(-5), now, quota(0.95, hours(9))))
    }

    // 지금 실행할 수 없는 이유. 실행할 수 있으면 "-"다.
    private fun find(state: ResourceState): String = state.findObstacle(testAgent(), now)?.let { listOfNotNull(it.reason, it.until).joinToString(":") } ?: "-"

    private fun state(
        type: ResourceType = ResourceType.CLAUDE_SUBSCRIPTION,
        spent: String = "0",
        reserved: String = "0",
        running: Int = 0,
        quotas: List<LastQuota> = emptyList(),
        maxUtilization: Double = 0.9,
        lastLimit: LastLimit? = null,
    ) = ResourceState(
        AgentResource("a", type, 1, BigDecimal(100).takeIf { type.billing == BillingType.API_KEY }, maxUtilization),
        ResourceUsage(running, reserved.toBigDecimal(), spent.toBigDecimal()),
        quotas,
        lastLimit,
    )

    private fun quota(utilization: Double?, resetsAt: Instant?, readAt: Instant = now) =
        LastQuota(QuotaUsage("seven_day", utilization?.toBigDecimal(), utilization?.toBigDecimal(), "allowed", resetsAt), readAt)

    private fun hours(count: Long): Instant = now.plus(Duration.ofHours(count))
}
