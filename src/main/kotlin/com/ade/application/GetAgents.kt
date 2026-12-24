package com.ade.application

import com.ade.domain.AgentReader
import com.ade.domain.RegisteredAgent
import org.springframework.stereotype.Service

// 기능: 등록한 에이전트의 목록 조회. 에이전트마다 마지막 버전이다.
@Service
class GetAgents(
    private val agentReader: AgentReader,
) {
    fun execute(): List<RegisteredAgent> = agentReader.readAll()
}
