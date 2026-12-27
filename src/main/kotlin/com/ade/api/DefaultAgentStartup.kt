package com.ade.api

import com.ade.ConditionalOnAppMode
import com.ade.application.RegisterDefaultAgents
import com.ade.domain.DefaultAgentRegistration
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.SmartInitializingSingleton
import org.springframework.stereotype.Component

// 서버를 시작할 때 한 번, 요청을 받기 전에 실행한다. 등록하지 못해도 서버는 뜬다. 에이전트의 화면이 무엇이 없는지 보여 준다.
@Component
@ConditionalOnAppMode
class DefaultAgentStartup(
    private val registerDefaultAgents: RegisterDefaultAgents,
) : SmartInitializingSingleton {
    private val log: Logger = LoggerFactory.getLogger(javaClass)

    override fun afterSingletonsInstantiated() {
        val result: DefaultAgentRegistration = registerDefaultAgents.execute()
        result.registered.forEach { log.info("기본 에이전트를 등록했다: {}, 모델 {}", it.profile.name, it.profile.model) }
        if (result.failed.isNotEmpty()) log.warn("기본 에이전트에 맞는 자원이나 모델의 가격이 없거나 이름을 쓸 수 없어 등록하지 못했다: {}", result.failed)
    }
}
