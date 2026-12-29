package com.ade.domain

import com.ade.testAgent
import com.ade.testCodex
import com.ade.testResource
import java.math.BigDecimal
import java.time.Instant
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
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
            { AgentResources(listOf(testResource(ResourceType.ANTHROPIC_API_KEY, "a"), testResource(ResourceType.ANTHROPIC_API_KEY, "b"))) },
            { AgentResources(listOf(testResource(name = "a"), testResource(ResourceType.ANTHROPIC_API_KEY, name = "a"))) },
        ).forEachIndexed { index, create -> assertThrows(IllegalArgumentException::class.java, { create() }, "$index") }

        AgentResources(listOf(testResource(name = "a"), testResource(ResourceType.ANTHROPIC_API_KEY, "b"), testResource(ResourceType.OPENAI_API_KEY, "c")))
    }

    @Test
    @DisplayName("실행기마다 쓰는 자원이 정해져 있다. Claude Code와 Codex는 구독이 있으면 구독을, 없으면 API key를 쓴다. 나머지는 API key만 쓴다")
    fun findsByExecutor() {
        fun find(vararg types: ResourceType): String {
            val resources = AgentResources(types.map { testResource(it, it.name) })
            return AgentExecutor.entries.joinToString { executor ->
                try {
                    resources.findFor(testAgent(executor = executor)).name
                } catch (e: AgentRejectedException) {
                    "${e.rejection}"
                }
            }
        }

        assertEquals("CLAUDE_SUBSCRIPTION, OPENAI_API_KEY, ANTHROPIC_API_KEY", find(ResourceType.OPENAI_API_KEY, ResourceType.ANTHROPIC_API_KEY, ResourceType.CLAUDE_SUBSCRIPTION))
        assertEquals("ANTHROPIC_API_KEY, RESOURCE_NOT_REGISTERED, ANTHROPIC_API_KEY", find(ResourceType.ANTHROPIC_API_KEY))
        assertEquals("CLAUDE_SUBSCRIPTION, RESOURCE_NOT_REGISTERED, RESOURCE_NOT_REGISTERED", find(ResourceType.CLAUDE_SUBSCRIPTION))
        assertEquals("RESOURCE_NOT_REGISTERED, OPENAI_API_KEY, RESOURCE_NOT_REGISTERED", find(ResourceType.OPENAI_API_KEY))
        // Codex도 ChatGPT 구독이 있으면 구독만 쓴다. 구독이 한도에 걸려도 API key로 바꾸지 않는다. 구독으로 하던 일에 말없이 돈이 들지 않게 한다.
        assertEquals("RESOURCE_NOT_REGISTERED, CODEX_SUBSCRIPTION, RESOURCE_NOT_REGISTERED", find(ResourceType.OPENAI_API_KEY, ResourceType.CODEX_SUBSCRIPTION))
        assertEquals("RESOURCE_NOT_REGISTERED, CODEX_SUBSCRIPTION, RESOURCE_NOT_REGISTERED", find(ResourceType.CODEX_SUBSCRIPTION))
    }

    @Test
    @DisplayName("한 번 실행할 예산도 안 되는 자원을 쓰는 에이전트는 거절한다. 여럿이면 맞는 것만 남기고, 하나도 없으면 첫 번째의 이유로 거절한다")
    fun rejectsSmallBudget() {
        // 상한이 5달러면 6달러를 예약한다.
        val resources = AgentResources(listOf(AgentResource("small", ResourceType.ANTHROPIC_API_KEY, 1, BigDecimal("5.9"))))
        val big = RegisteredAgent(1, testAgent(name = "big"), Instant.EPOCH)
        val small = RegisteredAgent(1, testAgent(name = "small", budgetUsd = BigDecimal(4)), Instant.EPOCH)
        val codex = RegisteredAgent(1, testCodex(), Instant.EPOCH)

        assertEquals(mapOf("small" to "small"), resources.findForEach(listOf(big, codex, small)).map { (agent, resource) -> agent.profile.name to resource.name }.toMap())
        assertEquals(AgentRejection.RESOURCE_BUDGET_TOO_SMALL, assertThrows(AgentRejectedException::class.java) { resources.findForEach(listOf(big, codex)) }.rejection)
        assertEquals(AgentRejection.RESOURCE_NOT_REGISTERED, assertThrows(AgentRejectedException::class.java) { resources.findForEach(listOf(codex, big)) }.rejection)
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
        AgentResource("resource", type, concurrency, budgetUsd = budget?.toBigDecimal())
}
