package com.ade.domain

import com.ade.testAgent
import com.ade.testResource
import java.math.BigDecimal
import java.time.Duration
import java.time.Instant
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test

class AgentResourceTest {
    @Test
    @DisplayName("맞지 않는 자원은 등록하지 못한다")
    fun rejectsInvalidResources() {
        listOf(
            { resource(ResourceType.CLAUDE_SUBSCRIPTION, concurrency = 2) },
            { resource(ResourceType.CLAUDE_SUBSCRIPTION, budget = "10") },
            { resource(ResourceType.ANTHROPIC_API_KEY) },
            { resource(ResourceType.ANTHROPIC_API_KEY, budget = "0") },
            { resource(ResourceType.ANTHROPIC_API_KEY, budget = "10", concurrency = 0) },
            { AgentResources(listOf(testResource(name = "a"), testResource(name = "b"))) },
            { AgentResources(listOf(testResource(name = "a"), testResource(ResourceType.ANTHROPIC_API_KEY, name = "a"))) },
        ).forEachIndexed { index, create -> assertThrows(IllegalArgumentException::class.java, { create() }, "$index") }

        AgentResources(listOf(testResource(name = "a"), testResource(ResourceType.ANTHROPIC_API_KEY, "b"), testResource(ResourceType.ANTHROPIC_API_KEY, "c")))
    }

    @Test
    @DisplayName("에이전트의 자원은 등록했고, 실행기에 맞고, 한 번 실행할 예산이 있어야 한다. 순서면 하나라도 맞지 않으면 거절한다")
    fun findsCandidates() {
        val resources = AgentResources(
            listOf(
                testResource(name = "claude"), testResource(ResourceType.ANTHROPIC_API_KEY, "key"),
                AgentResource("small", ResourceType.ANTHROPIC_API_KEY, 1, null, BigDecimal("5.9")), testResource(ResourceType.OPENAI_API_KEY, "openai"),
            ),
        )
        fun candidates(mode: SelectionMode, vararg names: String): List<String> =
            resources.candidates(testAgent(selection = ResourceSelection(mode, names.toList()))).map { it.name }
        fun rejection(mode: SelectionMode, vararg names: String): AgentRejection =
            assertThrows(AgentRejectedException::class.java) { candidates(mode, *names) }.rejection

        assertEquals(listOf("claude"), candidates(SelectionMode.FIXED, "claude"))
        assertEquals(listOf("key", "claude"), candidates(SelectionMode.ORDERED, "key", "claude"))
        assertEquals(listOf("claude", "key"), candidates(SelectionMode.AUTOMATIC))
        assertEquals(AgentRejection.RESOURCE_NOT_REGISTERED, rejection(SelectionMode.FIXED, "none"))
        assertEquals(AgentRejection.RESOURCE_BUDGET_TOO_SMALL, rejection(SelectionMode.ORDERED, "claude", "small"))
        assertEquals(AgentRejection.RESOURCE_NOT_SUPPORTED, rejection(SelectionMode.ORDERED, "claude", "openai"))
    }

    @Test
    @DisplayName("실행기마다 정한 종류의 자원만 받는다")
    fun rejectsEveryUnsupportedType() {
        val supported = mapOf(
            AgentExecutor.CLAUDE_CLI to setOf(ResourceType.CLAUDE_SUBSCRIPTION, ResourceType.ANTHROPIC_API_KEY),
            AgentExecutor.CODEX_CLI to setOf(ResourceType.OPENAI_API_KEY),
            AgentExecutor.SPRING_AI to setOf(ResourceType.ANTHROPIC_API_KEY),
        )
        for (executor: AgentExecutor in AgentExecutor.entries) {
            for (type: ResourceType in ResourceType.entries) {
                val resources = AgentResources(listOf(testResource(type)))
                val agent: AgentProfile = testAgent().copy(executor = executor)
                val accepted: Boolean = runCatching { resources.candidates(agent) }
                    .onFailure { assertEquals(AgentRejection.RESOURCE_NOT_SUPPORTED, (it as AgentRejectedException).rejection) }.isSuccess
                assertEquals(type in supported.getValue(executor), accepted, "$executor $type")
            }
        }
    }

    @Test
    @DisplayName("쓸 수 있는 기간이 끝나기 전에 시간 상한까지 실행할 수 있어야 한다")
    fun checksExpiry() {
        val end: Instant = Instant.parse("2026-01-31T15:00:00Z")
        val expiring = AgentResource("a", ResourceType.CLAUDE_SUBSCRIPTION, 1, end, null)

        assertTrue(expiring.lasts(end.minusSeconds(1800), Duration.ofMinutes(30)))
        assertFalse(expiring.lasts(end.minusSeconds(1799), Duration.ofMinutes(30)))
        assertTrue(testResource().lasts(end, Duration.ofMinutes(30)))
    }

    @Test
    @DisplayName("쓴 양을 끝까지 알면 그 금액을, 모르면 적어도 예약한 금액을 예산에서 뺀다. 시작하지 않았으면 빼지 않는다")
    fun charges() {
        val reservation = Reservation(testResource(ResourceType.ANTHROPIC_API_KEY), testResource(ResourceType.ANTHROPIC_API_KEY).reservationFor(testAgent()), "이유")
        assertEquals(BigDecimal("6.000000"), reservation.usd)

        fun charge(vararg costs: String?, complete: Boolean = true): String =
            reservation.charge(result(AgentUsage(costs.map { ModelUsage("m", 1, 1, 0, 0, it?.toBigDecimal()) }, complete)))!!.stripTrailingZeros().toPlainString()
        assertEquals("1.5", charge("1", "0.5"))
        assertEquals("7", charge("7"))
        assertEquals("6", charge("1", null))
        assertEquals("6", charge("1", complete = false))
        assertEquals("7", charge("7", complete = false))
        assertEquals(BigDecimal("6.000000"), reservation.charge(result(usage = null)))
        assertEquals(BigDecimal.ZERO, reservation.charge(AgentResult(AgentOutcome.FAILED, agentStarted = false)))
        assertNull(Reservation(testResource(), usd = null, reason = "이유").charge(result(usage = null)))
    }

    private fun result(usage: AgentUsage?) = AgentResult(AgentOutcome.SUCCEEDED, usage = usage)

    private fun resource(type: ResourceType, budget: String? = null, concurrency: Int = 1) =
        AgentResource("resource", type, concurrency, expiresAt = null, budgetUsd = budget?.toBigDecimal())
}
