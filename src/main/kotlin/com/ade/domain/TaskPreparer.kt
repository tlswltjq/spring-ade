package com.ade.domain

import com.ade.ConditionalOnWorker
import org.springframework.stereotype.Component

// agent를 실행하기 전에 서버가 준비한다. 이슈를 먼저 읽는다. 맡을 수 없는 이슈면 저장소를 받지 않고 끝난다.
@Component
@ConditionalOnWorker
class TaskPreparer(
    private val promptWriter: PromptWriter,
    private val workspaceManager: WorkspaceManager,
) {
    fun prepare(claimed: ClaimedTask): AgentJob {
        val prompt: String = promptWriter.write(claimed.task)
        return AgentJob(claimed.attempt, workspaceManager.prepare(claimed.task), prompt)
    }
}
