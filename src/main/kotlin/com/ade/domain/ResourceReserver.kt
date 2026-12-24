package com.ade.domain

import com.ade.storage.ResourceRepository
import java.math.BigDecimal
import java.time.Clock
import java.time.Instant
import org.springframework.stereotype.Component

// 에이전트를 실행할 자원을 골라 자리와 예산을 예약한다. 예약은 RUNNING인 시도나 분석 그 자체다. 끝나면 자리가 돌아온다.
@Component
class ResourceReserver(
    private val agentResources: AgentResources,
    private val resourceRepository: ResourceRepository,
    private val resourceReader: ResourceReader,
    private val resourceChooser: ResourceChooser,
    private val clock: Clock,
) {
    // 지금 쓸 수 있는 자원이 없으면 null이다. 에이전트를 등록한 뒤에 자원의 설정이 바뀌어 맞지 않으면 AgentRejectedException이다.
    // 부르는 쪽의 트랜잭션에서 자원을 잠근다. 같은 트랜잭션에서 시도나 분석을 저장해야 예약이 된다. 그 전에 끝난 예약을 보려면 READ COMMITTED여야 한다.
    fun reserve(agent: AgentProfile): Reservation? {
        val candidates: List<AgentResource> = agentResources.candidates(agent)
        // 고르는 동안 상태가 바뀌지 않게 후보를 모두 잠근다. 에이전트마다 순서가 달라도 서로 기다리다 멈추지 않게 이름 순서로 잠근다.
        candidates.map { it.name }.sorted().forEach { resourceRepository.lock(it) }
        val states: List<ResourceState> = candidates.map { resourceReader.read(it) }
        val now: Instant = Instant.now(clock)
        val choice: ResourceChoice = resourceChooser.choose(agent, states, now)
        val chosen: ResourceState = states.find { it.resource === choice.resource } ?: return null
        return Reservation(chosen.resource, chosen.resource.reservationFor(agent), describe(agent.selection.mode, chosen, choice.unavailable, now))
    }

    private fun describe(mode: SelectionMode, chosen: ResourceState, unavailable: List<UnavailableResource>, now: Instant): String {
        val rule: String = when (mode) {
            SelectionMode.FIXED -> "에이전트에 적은 자원입니다."
            SelectionMode.ORDERED -> "에이전트에 적은 차례에서 쓸 수 있는 첫 자원입니다."
            SelectionMode.AUTOMATIC -> {
                val nextLoss: String = chosen.nextLoss(now)?.let { "한도의 초기화나 마지막 날이 $it(UTC)로 가장 가깝습니다" } ?: "한도의 초기화나 마지막 날을 모릅니다"
                "배분 규칙으로 골랐습니다. ${if (chosen.resource.type.billing == BillingType.SUBSCRIPTION) "구독이고" else "쓸 수 있는 구독이 없어 API key를 쓰고"}, $nextLoss."
            }
        }
        return (listOf(rule) + unavailable.map { "${it.resource.name}: ${it.reason.description}." }).joinToString(" ")
    }
}

class Reservation(
    val resource: AgentResource,
    // 예약한 금액. 예산이 없는 자원이면 없다.
    val usd: BigDecimal?,
    // 이 자원을 고른 이유.
    val reason: String,
) {
    fun charge(result: AgentResult): BigDecimal? = charge(result.usage, result.agentStarted)

    // 실행이 끝난 뒤 예산에서 뺄 금액. 예산이 없는 자원이면 없다.
    // started가 false면 token을 쓰지 않은 것이 확실하다. usage가 없으면 쓴 양을 모르는 것이다.
    fun charge(usage: AgentUsage?, started: Boolean): BigDecimal? {
        if (usd == null) return null
        if (!started) return BigDecimal.ZERO
        val costs: List<BigDecimal?> = usage?.models.orEmpty().map { it.estimatedCostUsd }
        val known: BigDecimal = costs.filterNotNull().fold(BigDecimal.ZERO, BigDecimal::add)
        // 쓴 양을 모르거나 일부만 알면 예약한 만큼은 썼다고 본다. 예산을 넘기지 않는 쪽이다.
        val complete: Boolean = usage?.complete == true && null !in costs
        return if (complete) known else known.max(usd)
    }
}
