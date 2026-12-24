package com.ade.domain

import com.ade.ConditionalOnWorker
import org.springframework.stereotype.Component

// agent를 실행하기 전에 서버가 준비한다. 이슈를 먼저 읽는다. 맡을 수 없는 이슈면 저장소를 받지 않고 끝난다.
@Component
@ConditionalOnWorker
class TaskPreparer(
    private val targetRepositories: TargetRepositories,
    private val promptWriter: PromptWriter,
    private val workspaceManager: WorkspaceManager,
) {
    fun prepare(claimed: ClaimedTask, assignment: AgentAssignment): AgentJob {
        // 접수한 뒤에 서버를 다시 켜면 설정이 바뀌었을 수 있다.
        val repository: TargetRepository = targetRepositories.find(claimed.task.repo)
            ?: throw TaskPreparationException("설정(ade.repositories)에서 빠진 저장소입니다.")
        val prompt: String = promptWriter.write(claimed.task)
        return AgentJob(claimed.attempt, assignment, workspaceManager.prepare(claimed.task), repository.image, prompt, claimed.cancel)
    }
}
