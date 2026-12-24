package com.ade.domain

import com.ade.storage.AgentRepository
import java.time.Clock
import java.time.Instant
import org.springframework.stereotype.Component
import org.springframework.transaction.annotation.Transactional

// 에이전트를 등록하거나 고친다. 쓸 수 없는 자원을 적었으면 AgentRejectedException이다.
@Component
class AgentRegistrar(
    private val agentRepository: AgentRepository,
    private val agentResources: AgentResources,
    private val clock: Clock,
) {
    // 마지막 버전과 내용이 같으면 그 버전을 돌려준다. 같은 요청을 다시 보내도 버전이 늘지 않는다.
    @Transactional
    fun register(profile: AgentProfile): RegisteredAgent {
        // 자원 여럿 가운데 고르는 것은 아직 없다(#40).
        if (profile.selection.mode != SelectionMode.FIXED) throw AgentRejectedException(AgentRejection.SELECTION_NOT_SUPPORTED)
        agentResources.candidates(profile)

        val now: Instant = Instant.now(clock)
        agentRepository.lock(profile.name, now)
        val latest: RegisteredAgent? = agentRepository.findLatest(profile.name)
        if (latest != null && latest.profile.hasSameContent(profile)) return latest
        val agent = RegisteredAgent((latest?.version ?: 0) + 1, profile, now)
        agentRepository.append(agent)
        return agent
    }
}
