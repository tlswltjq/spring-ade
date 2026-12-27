package com.ade.application

import com.ade.domain.AgentProfile
import com.ade.domain.AgentRegistrar
import com.ade.domain.RegisteredAgent
import org.springframework.stereotype.Service

// 기능: 에이전트 등록. 이미 있는 이름이면 고쳐 새 버전으로 남긴다.
@Service
class RegisterAgent(
    private val agentRegistrar: AgentRegistrar,
) {
    fun execute(profile: AgentProfile): RegisteredAgent = agentRegistrar.register(profile)

    // expectedVersion은 고치는 화면을 열 때의 버전이다. 그사이 새 버전이 생겼으면 거절한다.
    fun execute(profile: AgentProfile, expectedVersion: Int?): RegisteredAgent = agentRegistrar.register(profile, expectedVersion)
}
