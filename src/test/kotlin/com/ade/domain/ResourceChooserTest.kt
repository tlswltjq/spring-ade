package com.ade.domain

import com.ade.testAgent
import java.math.BigDecimal
import java.time.Duration
import java.time.Instant
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test

class ResourceChooserTest {
    private val now: Instant = Instant.parse("2026-01-10T00:00:00Z")

    @Test
    @DisplayName("고정과 순서는 적은 차례대로 쓸 수 있는 첫 자원을, 맡김은 구독 가운데 초기화 시각을 모르는 것, 한도나 기간이 먼저 끝날 것의 차례로 고르고 구독이 없으면 API key를 고른다")
    fun choosesByMode() {
        val key: ResourceState = state("key", ResourceType.ANTHROPIC_API_KEY)
        val plain: ResourceState = state("plain")
        val unused: ResourceState = state("unused", expiresAt = hours(48))
        val expiring: ResourceState = state("expiring", expiresAt = hours(48), quotas = listOf(quota(0.5, hours(100))))
        val resetting: ResourceState = state("resetting", quotas = listOf(quota(0.5, hours(100)), quota(0.1, hours(3))))
        // 방금 써서 5시간 한도가 곧 초기화된다.
        val justUsed: ResourceState = state("just-used", quotas = listOf(quota(0.5, hours(100)), quota(0.1, hours(1), window = "five_hour")))
        // 이미 지난 초기화 시각은 보지 않는다.
        val reset: ResourceState = state("reset", quotas = listOf(quota(0.5, hours(-1))))
        val busy: ResourceState = state("busy", running = 1)

        assertEquals("key", choose(SelectionMode.FIXED, key))
        assertEquals("- busy:CONCURRENCY", choose(SelectionMode.FIXED, busy))
        assertEquals("key", choose(SelectionMode.ORDERED, key, resetting))
        assertEquals("key busy:CONCURRENCY", choose(SelectionMode.ORDERED, busy, key, plain))
        assertEquals("resetting", choose(SelectionMode.AUTOMATIC, key, expiring, resetting))
        assertEquals("expiring", choose(SelectionMode.AUTOMATIC, key, justUsed, expiring))
        // 한 번 써야 초기화 시각을 안다. 그런 것끼리는 기간이 먼저 끝날 것, 설정에 적은 것의 순서다.
        assertEquals("plain", choose(SelectionMode.AUTOMATIC, key, resetting, plain))
        assertEquals("unused", choose(SelectionMode.AUTOMATIC, key, plain, unused, resetting))
        assertEquals("reset", choose(SelectionMode.AUTOMATIC, key, reset, plain))
        assertEquals("key busy:CONCURRENCY", choose(SelectionMode.AUTOMATIC, key, busy))
        // API key끼리도 기간이 먼저 끝날 것부터 쓴다.
        val expiringKey: ResourceState = state("expiring-key", ResourceType.ANTHROPIC_API_KEY, expiresAt = hours(48))
        assertEquals("expiring-key", choose(SelectionMode.AUTOMATIC, key, expiringKey))
    }

    @Test
    @DisplayName("기간, 예산, 한도, 동시 실행 수 가운데 하나라도 걸리면 쓰지 않는다. 오래 가는 이유를 먼저 적는다")
    fun findsUnavailableReason() {
        // 에이전트의 시간 상한은 1분, 예약은 6달러다.
        assertEquals("a", choose(SelectionMode.FIXED, state("a", expiresAt = now.plusSeconds(60))))
        assertEquals("- a:LAST_DAY", choose(SelectionMode.FIXED, state("a", expiresAt = now.plusSeconds(59), running = 1)))
        assertEquals("a", choose(SelectionMode.FIXED, state("a", ResourceType.ANTHROPIC_API_KEY, spent = "94")))
        assertEquals("- a:BUDGET", choose(SelectionMode.FIXED, state("a", ResourceType.ANTHROPIC_API_KEY, spent = "94.01", running = 1)))
        assertEquals("- a:QUOTA:${hours(5)}", choose(SelectionMode.FIXED, state("a", quotas = listOf(quota(0.95, hours(5))), running = 1)))
        // 맡아 둔 금액이 돌아와도 모자라면 다 쓴 것이다. 기다리라고 하지 않는다.
        assertEquals("a", choose(SelectionMode.FIXED, state("a", ResourceType.ANTHROPIC_API_KEY, spent = "88", reserved = "6")))
        assertEquals("- a:RESERVED", choose(SelectionMode.FIXED, state("a", ResourceType.ANTHROPIC_API_KEY, spent = "94", reserved = "0.01", running = 1)))
        assertEquals("- a:BUDGET", choose(SelectionMode.FIXED, state("a", ResourceType.ANTHROPIC_API_KEY, spent = "94.01", reserved = "3", running = 1)))
    }

    @Test
    @DisplayName("사용률이 기준을 넘은 한도가 있으면 모두 초기화될 때까지 쓰지 않는다. 초기화 시각을 모르면 읽고 한 시간 뒤까지다")
    fun pausesUntilReset() {
        fun chooseWith(vararg quotas: LastQuota, maxUtilization: Double = 0.9): String =
            choose(SelectionMode.FIXED, state("a", quotas = quotas.toList(), maxUtilization = maxUtilization))

        assertEquals("a", chooseWith(quota(0.9, hours(1))))
        assertEquals("- a:QUOTA:${hours(1)}", chooseWith(quota(0.91, hours(1))))
        assertEquals("- a:QUOTA:${hours(9)}", chooseWith(quota(0.91, hours(1)), quota(0.95, hours(9)), quota(0.5, hours(20))))
        assertEquals("a", chooseWith(quota(1.0, now)))
        assertEquals("a", chooseWith(quota(null, hours(1))))
        assertEquals("- a:QUOTA:${now.plusSeconds(1800)}", chooseWith(quota(0.95, null, readAt = now.minusSeconds(1800))))
        assertEquals("a", chooseWith(quota(0.95, null, readAt = now.minusSeconds(3600))))
        assertEquals("- a:QUOTA:${hours(1)}", chooseWith(quota(0.51, hours(1)), maxUtilization = 0.5))
        assertEquals("a", chooseWith(quota(1.0, hours(1)), maxUtilization = 1.0))
    }

    @Test
    @DisplayName("한도에 걸린 자원은 초기화될 때까지 쓰지 않는다. 초기화 시각을 모르거나 이미 지난 값이면 걸리고 한 시간 뒤까지다")
    fun waitsForLimitReset() {
        fun chooseWith(hitAt: Instant, resetsAt: Instant?, vararg quotas: LastQuota): String =
            choose(SelectionMode.FIXED, state("a", lastLimit = LastLimit(hitAt, resetsAt), quotas = quotas.toList()))

        assertEquals("- a:LIMIT:${hours(3)}", chooseWith(hours(-1), hours(3)))
        assertEquals("a", chooseWith(hours(-5), now))
        assertEquals("- a:LIMIT:${hours(1)}", chooseWith(now, null))
        assertEquals("- a:LIMIT:${hours(1)}", chooseWith(now, hours(-2)))
        assertEquals("a", chooseWith(hours(-1), null))
        // 다른 한도가 더 늦게 초기화되면 그때까지다.
        assertEquals("- a:LIMIT:${hours(9)}", chooseWith(now, hours(3), quota(0.95, hours(9)), quota(0.5, hours(20))))
        assertEquals("- a:QUOTA:${hours(9)}", chooseWith(hours(-5), now, quota(0.95, hours(9))))
    }

    // 고른 자원과, 그보다 먼저 보았지만 쓸 수 없던 자원.
    private fun choose(mode: SelectionMode, vararg candidates: ResourceState): String {
        val names: List<String> = if (mode == SelectionMode.AUTOMATIC) emptyList() else candidates.map { it.resource.name }
        val choice: ResourceChoice = ResourceChooser().choose(testAgent(selection = ResourceSelection(mode, names)), candidates.toList(), now)
        return (listOf(choice.resource?.name ?: "-") + choice.unavailable.map { listOfNotNull(it.resource.name, it.reason, it.until).joinToString(":") }).joinToString(" ")
    }

    private fun state(
        name: String,
        type: ResourceType = ResourceType.CLAUDE_SUBSCRIPTION,
        expiresAt: Instant? = null,
        spent: String = "0",
        reserved: String = "0",
        running: Int = 0,
        quotas: List<LastQuota> = emptyList(),
        maxUtilization: Double = 0.9,
        lastLimit: LastLimit? = null,
    ) = ResourceState(
        AgentResource(name, type, 1, expiresAt, BigDecimal(100).takeIf { type.billing == BillingType.API_KEY }, maxUtilization),
        ResourceUsage(running, reserved.toBigDecimal(), spent.toBigDecimal()),
        quotas,
        lastLimit,
    )

    private fun quota(utilization: Double?, resetsAt: Instant?, readAt: Instant = now, window: String = "seven_day") =
        LastQuota(QuotaUsage(window, utilization?.toBigDecimal(), utilization?.toBigDecimal(), "allowed", resetsAt), readAt)

    private fun hours(count: Long): Instant = now.plus(Duration.ofHours(count))
}
