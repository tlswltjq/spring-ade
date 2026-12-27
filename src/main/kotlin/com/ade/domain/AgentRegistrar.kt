package com.ade.domain

import com.ade.storage.AgentRepository
import java.time.Clock
import java.time.Instant
import org.springframework.stereotype.Component
import org.springframework.transaction.support.TransactionTemplate

// 에이전트를 등록하거나 고친다. 등록할 수 없으면 AgentRejectedException이다.
@Component
class AgentRegistrar(
    private val agentRepository: AgentRepository,
    private val agentReader: AgentReader,
    private val agentResources: AgentResources,
    private val modelPrices: ModelPrices,
    private val transactionTemplate: TransactionTemplate,
    private val clock: Clock,
) {
    // 마지막 버전과 내용이 같으면 그 버전을 돌려준다. 같은 요청을 다시 보내도 버전이 늘지 않는다.
    // expectedVersion은 고치는 화면을 열 때의 버전이다. 그사이 새 버전이 생겼으면 거절한다. 모르면(API) 적지 않는다.
    fun register(profile: AgentProfile, expectedVersion: Int? = null): RegisteredAgent {
        if (!profile.allowedTools.all { profile.executor.supports(it) }) throw AgentRejectedException(AgentRejection.TOOL_NOT_SUPPORTED)
        // 가격이 없으면 금액 상한을 지킬 수 없다.
        if (profile.executor.pricedByServer && modelPrices.find(profile.model) == null) {
            throw AgentRejectedException(AgentRejection.MODEL_PRICE_NOT_REGISTERED)
        }
        agentResources.candidates(profile)
        // 잠근 뒤에 거절하면 만든 행을 되돌린다. 이런 요청이 겹치면 deadlock이 난다. 에이전트는 지우지도, 실행기를 바꾸지도 않으므로 잠그기 전에 보아도 된다.
        if (profile.fallback != null && !canBeFollowed(profile, profile.fallback)) throw AgentRejectedException(AgentRejection.FALLBACK_NOT_SUITABLE)
        return checkNotNull(transactionTemplate.execute { append(profile, expectedVersion) })
    }

    private fun append(profile: AgentProfile, expectedVersion: Int?): RegisteredAgent {
        val now: Instant = Instant.now(clock)
        // 처음 읽은 때의 상태를 끝까지 보므로, 읽기 전에 잠근다. fallback도 함께 잠가야 서로를 적는 두 요청이 상대를 기다리다 멈추지 않는다.
        // 없던 이름이면 행이 생기지만, 아래에서 거절하면 되돌아간다.
        listOfNotNull(profile.name, profile.fallback).distinct().sorted().forEach { agentRepository.lock(it, now) }
        profile.fallback?.let { checkFallback(profile, it) }
        val latest: RegisteredAgent? = agentRepository.findLatest(profile.name)
        // 이미 저장한 것을 다시 보냈거나 남이 똑같이 저장했다.
        if (latest != null && latest.profile.executor == profile.executor && latest.profile.hasSameContent(profile)) return latest
        if (expectedVersion != null && latest?.version != expectedVersion) throw AgentRejectedException(AgentRejection.VERSION_CHANGED)
        // 맡긴 작업은 이름으로 마지막 버전을 쓴다. 실행기가 바뀌면 기다리던 작업을 실행할 수 없다.
        if (latest != null && latest.profile.executor != profile.executor) throw AgentRejectedException(AgentRejection.EXECUTOR_CHANGED)
        val agent = RegisteredAgent((latest?.version ?: 0) + 1, profile, now)
        agentRepository.append(agent)
        return agent
    }

    // 코드를 고치는 에이전트의 일은 코드를 고칠 수 있는 것만 이어 맡는다.
    private fun canBeFollowed(profile: AgentProfile, fallback: String): Boolean {
        val next: AgentProfile? = agentReader.findForTask(fallback)?.profile
        return profile.executor.work == AgentWork.TASK && next != null && (next.canChangeCode || !profile.canChangeCode)
    }

    private fun checkFallback(profile: AgentProfile, fallback: String) {
        val chain: List<RegisteredAgent> = agentReader.findChain(fallback)
        if ((listOf(fallback) + chain.map { it.profile.name }).any { it == profile.name }) {
            throw AgentRejectedException(AgentRejection.FALLBACK_NOT_SUITABLE)
        }
    }
}
