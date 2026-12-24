package com.ade.domain

import com.ade.storage.AgentRepository
import java.time.Clock
import java.time.Instant
import org.springframework.stereotype.Component
import org.springframework.transaction.annotation.Transactional

// 에이전트를 등록하거나 고친다. 등록할 수 없으면 AgentRejectedException이다.
@Component
class AgentRegistrar(
    private val agentRepository: AgentRepository,
    private val agentResources: AgentResources,
    private val modelPrices: ModelPrices,
    private val clock: Clock,
) {
    // 마지막 버전과 내용이 같으면 그 버전을 돌려준다. 같은 요청을 다시 보내도 버전이 늘지 않는다.
    @Transactional
    fun register(profile: AgentProfile): RegisteredAgent {
        if (profile.executor.tools?.containsAll(profile.allowedTools) == false) throw AgentRejectedException(AgentRejection.TOOL_NOT_SUPPORTED)
        // Claude Code는 비용을 스스로 계산하지만, 분석은 서버가 가격표로 계산한다. 가격이 없으면 금액 상한을 지킬 수 없다.
        if (profile.executor == AgentExecutor.SPRING_AI && modelPrices.find(profile.model) == null) {
            throw AgentRejectedException(AgentRejection.MODEL_PRICE_NOT_REGISTERED)
        }
        agentResources.candidates(profile)

        val now: Instant = Instant.now(clock)
        agentRepository.lock(profile.name, now)
        val latest: RegisteredAgent? = agentRepository.findLatest(profile.name)
        // 맡긴 작업은 이름으로 마지막 버전을 쓴다. 실행기가 바뀌면 기다리던 작업을 실행할 수 없다.
        if (latest != null && latest.profile.executor != profile.executor) throw AgentRejectedException(AgentRejection.EXECUTOR_CHANGED)
        if (latest != null && latest.profile.hasSameContent(profile)) return latest
        val agent = RegisteredAgent((latest?.version ?: 0) + 1, profile, now)
        agentRepository.append(agent)
        return agent
    }
}
