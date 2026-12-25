package com.ade.application

import com.ade.domain.AgentReader
import com.ade.domain.DefaultAgents
import org.springframework.stereotype.Service

// 기능: 설정한 기본 에이전트의 이름 조회.
@Service
class GetDefaultAgents(
    private val agentReader: AgentReader,
) {
    fun execute(): DefaultAgents = agentReader.defaults
}
