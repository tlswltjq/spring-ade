package com.ade.domain

import com.ade.ConditionalOnAppMode
import com.ade.storage.AgentRepository
import org.springframework.stereotype.Component

// 기본 에이전트가 아직 없으면 등록한다. 처음 쓰는 사람이 에이전트를 만들지 않고 작업을 맡기게 하려는 것이다.
// 같은 이름이 있으면 사람이 고친 것일 수 있어 건드리지 않는다.
@Component
@ConditionalOnAppMode
class DefaultAgentRegistrar(
    private val agentRepository: AgentRepository,
    private val agentRegistrar: AgentRegistrar,
    private val defaults: DefaultAgents,
) {
    // 새로 등록한 것과 등록하지 못한 이름을 돌려준다.
    fun registerMissing(): DefaultAgentRegistration {
        val tasks: List<String> = defaults.repositoriesByTaskAgent.keys.filterNotNull().filter(::isMissing)
        // 작업의 것과 이름이 같으면 이미 등록했다.
        val analysis: String? = defaults.analysis?.takeIf { it !in tasks && isMissing(it) }
        val results: Map<String, RegisteredAgent?> = tasks.associateWith { registerFirst(it, StarterAgents::forTask) } + listOfNotNull(analysis).associateWith { registerFirst(it, StarterAgents::forAnalysis) }
        return DefaultAgentRegistration(results.values.filterNotNull(), results.filterValues { it == null }.keys.toList())
    }

    private fun isMissing(name: String): Boolean = agentRepository.findLatest(name) == null

    // 앞의 것부터 등록해 본다. 맞는 자원이나 모델의 가격이 없거나 설정에 적은 이름을 쓸 수 없으면 등록하지 못한다.
    private fun registerFirst(name: String, choicesFor: (String) -> List<AgentProfile>): RegisteredAgent? {
        val choices: List<AgentProfile> = try {
            choicesFor(name)
        } catch (e: IllegalArgumentException) {
            return null
        }
        return choices.firstNotNullOfOrNull {
            try {
                agentRegistrar.register(it)
            } catch (e: AgentRejectedException) {
                null
            }
        }
    }
}

class DefaultAgentRegistration(
    val registered: List<RegisteredAgent>,
    val failed: List<String>,
)
