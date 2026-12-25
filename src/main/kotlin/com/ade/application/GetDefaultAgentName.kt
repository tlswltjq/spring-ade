package com.ade.application

import com.ade.domain.AgentReader
import org.springframework.stereotype.Service

// 기능: 기본 에이전트의 이름 조회. 설정하지 않았으면 없다.
@Service
class GetDefaultAgentName(
    private val agentReader: AgentReader,
) {
    fun execute(): String? = agentReader.defaultName
}
