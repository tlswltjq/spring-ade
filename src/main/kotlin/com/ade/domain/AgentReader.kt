package com.ade.domain

import com.ade.storage.AgentRepository
import org.springframework.stereotype.Component

// 등록한 에이전트를 읽는다.
@Component
class AgentReader(
    private val agentRepository: AgentRepository,
    private val defaultAgent: DefaultAgent,
) {
    // 에이전트마다 마지막 버전. 이름 순서다.
    fun readAll(): List<RegisteredAgent> = agentRepository.findAllLatest()

    // 한 에이전트의 모든 버전. 새 것부터다.
    fun readVersions(name: String): List<RegisteredAgent> = agentRepository.findVersions(name).ifEmpty { throw AgentNotFoundException() }

    // 작업을 맡길 때 적은 이름. 적지 않았으면 기본 에이전트다. 등록되어 있지 않으면 AgentNotRegisteredException, 작업을 맡지 않는 실행기면 AgentNotSuitableException이다.
    fun resolveName(requested: String?): String =
        readFor(AgentExecutor.CLAUDE_CLI, requested ?: defaultAgent.name ?: throw AgentNotRegisteredException()).profile.name

    // 분석을 맡을 에이전트의 마지막 버전. 등록되어 있지 않으면 AgentNotRegisteredException, 분석을 맡지 않는 실행기면 AgentNotSuitableException이다.
    fun readForAnalysis(name: String): RegisteredAgent = readFor(AgentExecutor.SPRING_AI, name)

    // 그 작업을 맡을 에이전트의 이름. 기본 에이전트를 설정하지 않았으면 없을 수 있다.
    fun nameOf(task: Task): String? = task.agentName ?: defaultAgent.name

    // 그 작업을 맡을 에이전트의 마지막 버전. 등록되어 있지 않으면 null이다.
    // 에이전트를 적지 않은 옛 작업은 접수한 뒤에 바뀐 기본 에이전트가 맡는다. 그것이 작업을 맡지 않는 실행기여도 null이다.
    fun findFor(task: Task): RegisteredAgent? =
        nameOf(task)?.let { agentRepository.findLatest(it) }?.takeIf { it.profile.executor == AgentExecutor.CLAUDE_CLI }

    private fun readFor(executor: AgentExecutor, name: String): RegisteredAgent {
        val agent: RegisteredAgent = agentRepository.findLatest(name) ?: throw AgentNotRegisteredException()
        if (agent.profile.executor != executor) throw AgentNotSuitableException()
        return agent
    }
}
