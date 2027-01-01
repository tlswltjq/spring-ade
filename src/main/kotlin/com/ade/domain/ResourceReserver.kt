package com.ade.domain

import com.ade.storage.ResourceRepository
import java.math.BigDecimal
import java.time.Clock
import java.time.Instant
import org.springframework.stereotype.Component

// 에이전트를 실행할 자원의 자리와 예산을 예약한다. 예약은 RUNNING인 시도나 분석 그 자체다. 끝나면 자리가 돌아온다.
@Component
class ResourceReserver(
    private val agentResources: AgentResources,
    private val resourceRepository: ResourceRepository,
    private val resourceReader: ResourceReader,
    private val clock: Clock,
) {
    // 앞의 에이전트부터 보고, 자원을 지금 쓸 수 있는 첫 에이전트에 예약한다. 하나도 없으면 null이다.
    // 에이전트를 등록한 뒤에 자원의 설정이 바뀌어 맞지 않으면 건너뛴다. 모두 그러면 AgentRejectedException이다.
    // 부르는 쪽의 트랜잭션에서 자원을 잠근다. 같은 트랜잭션에서 시도나 분석을 저장해야 예약이 된다. 그 전에 끝난 예약을 보려면 READ COMMITTED여야 한다.
    fun reserve(agents: List<RegisteredAgent>): AgentAssignment? {
        val resources: Map<RegisteredAgent, AgentResource> = agentResources.findForEach(agents)
        // 보는 동안 상태가 바뀌지 않게 모두 잠근다. 에이전트의 차례가 달라도 서로 기다리다 멈추지 않게 이름 순서로 잠근다.
        resources.values.map { it.name }.distinct().sorted().forEach { resourceRepository.lock(it) }
        val now: Instant = Instant.now(clock)
        // 앞의 에이전트가 실행할 수 없는 이유.
        val skipped: MutableList<String> = mutableListOf()
        for (agent: RegisteredAgent in agents) {
            val profile: AgentProfile = agent.profile
            val resource: AgentResource? = resources[agent]
            val obstacle: String? = if (resource == null) "자원의 설정이 바뀌어 실행할 수 없습니다" else resourceReader.read(resource).findObstacle(profile, now)?.let { "${resource.name}: ${it.reason.description}" }
            if (resource != null && obstacle == null) {
                val reason: String? = if (skipped.isEmpty()) null else "앞의 에이전트가 실행할 수 없어 이어 맡았습니다. ${skipped.joinToString(", ")}."
                return AgentAssignment(agent, Reservation(resource, resource.reservationFor(profile), reason))
            }
            skipped += "${profile.name}($obstacle)"
        }
        return null
    }

    // 작업과 함께 실행할 짧은 일(이슈 분류)에 예약한다. 동시에 실행하는 수의 제한을 받지 않지만, 사용 한도와 예산은 똑같이 지킨다. 지금 쓸 수 없으면 그 이유를 돌려준다.
    // 자원의 설정이 바뀌어 맞지 않으면 AgentRejectedException이다. 트랜잭션은 reserve와 같게 쓴다.
    fun reserveAside(agent: RegisteredAgent): AsideReservation {
        val resource: AgentResource = agentResources.findFor(agent.profile)
        resourceRepository.lock(resource.name)
        val now = Instant.now(clock)
        resourceRepository.findTriageLimit(resource.name, now)?.let { until ->
            return AsideReservation.Unavailable(UnavailableResource(resource, UnavailableReason.LIMIT, until))
        }
        val obstacle: UnavailableResource? = resourceReader.read(resource).findObstacle(agent.profile, now)?.takeUnless { it.reason == UnavailableReason.CONCURRENCY }
        return if (obstacle != null) AsideReservation.Unavailable(obstacle) else AsideReservation.Reserved(AgentAssignment(agent, Reservation(resource, resource.reservationFor(agent.profile), reason = null)))
    }
}

sealed interface AsideReservation {
    class Reserved(val assignment: AgentAssignment) : AsideReservation

    class Unavailable(val obstacle: UnavailableResource) : AsideReservation
}

class Reservation(
    val resource: AgentResource,
    // 예약한 금액. 예산이 없는 자원이면 없다.
    val usd: BigDecimal?,
    // 앞의 에이전트 대신 이어 맡았으면 그 이유.
    val reason: String?,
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
