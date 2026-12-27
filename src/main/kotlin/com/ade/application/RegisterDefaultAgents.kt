package com.ade.application

import com.ade.ConditionalOnAppMode
import com.ade.domain.DefaultAgentRegistrar
import com.ade.domain.DefaultAgentRegistration
import org.springframework.stereotype.Service

// 기능: 없는 기본 에이전트를 등록하기. 서버를 시작할 때 한 번 한다.
@Service
@ConditionalOnAppMode
class RegisterDefaultAgents(
    private val defaultAgentRegistrar: DefaultAgentRegistrar,
) {
    fun execute(): DefaultAgentRegistration = defaultAgentRegistrar.registerMissing()
}
