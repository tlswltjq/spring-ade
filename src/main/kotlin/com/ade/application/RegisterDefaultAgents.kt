package com.ade.application

import com.ade.ConditionalOnAppMode
import com.ade.domain.DefaultAgentRegistrar
import com.ade.domain.DefaultAgentRegistration
import com.ade.domain.ReadOnlyAgentRegistrar
import org.springframework.stereotype.Service

// 기능: 없는 기본 에이전트를 등록하고, 서버가 만든 읽기만 하는 에이전트에 새로 더한 도구를 주기. 서버를 시작할 때 한 번 한다.
@Service
@ConditionalOnAppMode
class RegisterDefaultAgents(
    private val defaultAgentRegistrar: DefaultAgentRegistrar,
    private val readOnlyAgentRegistrar: ReadOnlyAgentRegistrar,
) {
    fun execute(): DefaultAgentRegistration {
        readOnlyAgentRegistrar.addMissingTools()
        return defaultAgentRegistrar.registerMissing()
    }
}
