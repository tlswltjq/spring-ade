package com.ade.application

import com.ade.domain.AgentReach
import com.ade.domain.AgentReachReader
import com.ade.domain.RecordAccess
import com.ade.domain.Viewer
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional

// 기능: 에이전트마다 어디에서 쓰는지 조회. 보는 사람이 볼 수 있는 프로젝트의 것만 센다.
@Service
class GetAgentReaches(
    private val recordAccess: RecordAccess,
    private val agentReachReader: AgentReachReader,
) {
    // 등록한 에이전트의 이름마다 있다.
    @Transactional(readOnly = true)
    fun execute(viewer: Viewer?): Map<String, AgentReach> = agentReachReader.readAll(recordAccess.scopeOf(viewer))
}
