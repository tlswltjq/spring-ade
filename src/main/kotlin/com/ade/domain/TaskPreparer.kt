package com.ade.domain

import com.ade.ConditionalOnWorker
import org.springframework.stereotype.Component

// agent를 실행하기 전에 서버가 준비한다. 이슈와 PR을 먼저 읽는다. 맡을 수 없는 이슈나 이미 끝난 PR이면 저장소를 받지 않고 끝난다.
@Component
@ConditionalOnWorker
class TaskPreparer(
    private val projectCatalog: ProjectCatalog,
    private val promptWriter: PromptWriter,
    private val mergeReviewPromptWriter: MergeReviewPromptWriter,
    private val workspaceManager: WorkspaceManager,
    private val taskFixReader: TaskFixReader,
    private val taskReader: TaskReader,
    private val taskInquirer: TaskInquirer,
    private val fixGuard: FixGuard,
    private val pullRequests: PullRequests,
    private val agentContainers: AgentContainers,
) {
    fun prepare(claimed: ClaimedTask, assignment: AgentAssignment): AgentJob {
        // 접수한 뒤에 서버를 다시 켜면 설정이 바뀌었을 수 있다.
        val repository: TargetRepository = projectCatalog.findFor(claimed.task)
            ?: throw TaskPreparationException(if (claimed.task.projectId == null) "설정(ade.repositories)에서 빠진 저장소입니다." else ProjectBlockedException.REASON)
        val fix: TaskFix? = taskFixReader.findCurrent(claimed.task)
        if (fix != null) fixGuard.requireOpen(claimed.task) else pullRequests.find(claimed.task)?.let { throw PullRequestExistsException(it) }
        val history: TaskHistory = taskReader.readHistory(claimed.task.id)
        val checkFailure: CheckFailure? = history.findCheckFailureBefore(claimed.attempt)
        val prompt: String = if (fix?.cause is FixCause.MergeReview) mergeReviewPromptWriter.write(claimed.task) else promptWriter.write(claimed.task, fix, checkFailure, taskInquirer.consult(history, claimed.attempt))
        agentContainers.prepare(repository.runtime, claimed.cancel)
        val workspace: Workspace = workspaceManager.prepare(claimed.task, fix, keepChanges = history.isWorkspaceKeptBefore(claimed.attempt), allowMovedBase = history.findAskedBefore(claimed.attempt) != null)
        // 충돌하는지는 작업 공간을 만들어 봐야 안다.
        val conflict: MergeConflict? = workspaceManager.findConflict(claimed.task)
        val fullPrompt: String = when {
            conflict != null -> "$prompt\n${promptWriter.writeConflict(claimed.task, conflict)}"
            workspace.leavesConflict -> "$prompt\n${promptWriter.writeLeftConflict(claimed.task)}"
            else -> prompt
        }
        return AgentJob(claimed.attempt, assignment, workspace, repository.runtime, fullPrompt, claimed.cancel)
    }
}
