package com.ade.application

import com.ade.ConditionalOnWorker
import com.ade.domain.AgentContainers
import com.ade.domain.ResourceRegistrar
import com.ade.domain.WorkspaceCleaner
import com.ade.domain.WorkspaceManager
import org.springframework.stereotype.Service

// 기능: worker가 작업을 꺼내기 전에 실행 환경을 확인하고, 자원을 등록하고, 지난번 서버가 남긴 것을 지운다. 지운 container의 수를 돌려준다.
@Service
@ConditionalOnWorker
class PrepareWorker(
    private val agentContainers: AgentContainers,
    private val workspaceManager: WorkspaceManager,
    private val workspaceCleaner: WorkspaceCleaner,
    private val resourceRegistrar: ResourceRegistrar,
) {
    fun execute(): Int {
        agentContainers.verifyEnvironment()
        resourceRegistrar.register()
        workspaceManager.cleanUp()
        val removed: Int = agentContainers.removeAll()
        agentContainers.removeUnused()
        workspaceCleaner.cleanUnused()
        return removed
    }
}
