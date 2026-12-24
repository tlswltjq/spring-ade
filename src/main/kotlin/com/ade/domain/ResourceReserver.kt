package com.ade.domain

import com.ade.storage.ResourceRepository
import java.math.BigDecimal
import java.time.Clock
import java.time.Instant
import org.springframework.stereotype.Component

// 자원의 자리와 예산을 예약한다. 예약은 RUNNING인 시도 그 자체다. 시도가 끝나면 자리가 돌아온다.
@Component
class ResourceReserver(
    private val resourceRepository: ResourceRepository,
    private val clock: Clock,
) {
    // 자리나 예산이 없거나 쓸 수 있는 기간이 끝나 가면 null이다.
    // 부르는 쪽의 트랜잭션에서 자원을 잠근다. 같은 트랜잭션에서 시도를 저장해야 예약이 된다. 그 전에 끝난 예약을 보려면 READ COMMITTED여야 한다.
    fun reserve(resource: AgentResource, agent: AgentProfile): Reservation? {
        if (!resource.lasts(Instant.now(clock), agent.timeLimit)) return null
        resourceRepository.lock(resource.name)
        val usage: ResourceUsage = resourceRepository.readUsage(resource.name)
        if (usage.running >= resource.concurrency) return null
        val usd: BigDecimal? = resource.reservationFor(agent)
        if (usd != null && usage.reservedUsd + usage.chargedUsd + usd > resource.budgetUsd) return null
        return Reservation(resource, usd)
    }
}

class Reservation(
    val resource: AgentResource,
    // 예약한 금액. 예산이 없는 자원이면 없다.
    val usd: BigDecimal?,
) {
    // 실행이 끝난 뒤 예산에서 뺄 금액. 예산이 없는 자원이면 없다.
    fun charge(result: AgentResult): BigDecimal? {
        if (usd == null) return null
        if (!result.agentStarted) return BigDecimal.ZERO
        val costs: List<BigDecimal?> = result.usage?.models.orEmpty().map { it.estimatedCostUsd }
        val known: BigDecimal = costs.filterNotNull().fold(BigDecimal.ZERO, BigDecimal::add)
        // 쓴 양을 모르거나 일부만 알면 예약한 만큼은 썼다고 본다. 예산을 넘기지 않는 쪽이다.
        val complete: Boolean = result.usage?.complete == true && null !in costs
        return if (complete) known else known.max(usd)
    }
}
