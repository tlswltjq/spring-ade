package com.ade.application

import com.ade.ConditionalOnWorker
import com.ade.domain.AgentContainers
import org.springframework.stereotype.Service

// 기능: worker가 작업을 꺼내기 전에 실행 환경을 확인하고, 지난번 서버가 남긴 container를 지운다. 지운 수를 돌려준다.
@Service
@ConditionalOnWorker
class PrepareWorker(
    private val agentContainers: AgentContainers,
) {
    fun execute(): Int {
        agentContainers.verifyEnvironment()
        return agentContainers.removeAll()
    }
}
