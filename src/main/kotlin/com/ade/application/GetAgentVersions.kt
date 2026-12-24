package com.ade.application

import com.ade.domain.AgentReader
import com.ade.domain.RegisteredAgent
import org.springframework.stereotype.Service

// 기능: 한 에이전트의 모든 버전 조회. 새 것부터다.
@Service
class GetAgentVersions(
    private val agentReader: AgentReader,
) {
    fun execute(name: String): List<RegisteredAgent> = agentReader.readVersions(name)
}
