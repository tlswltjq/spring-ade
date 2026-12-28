package com.ade.domain

import com.ade.ConditionalOnWorker
import com.ade.storage.PullRequestRepository
import org.springframework.beans.factory.ObjectProvider
import org.springframework.stereotype.Component

// agent를 실행하기 전에 서버가 준비한다. 이슈와 PR을 먼저 읽는다. 맡을 수 없는 이슈나 이미 끝난 PR이면 저장소를 받지 않고 끝난다.
@Component
@ConditionalOnWorker
class TaskPreparer(
    private val projectCatalog: ProjectCatalog,
    private val promptWriter: PromptWriter,
    private val mergeReviewPromptWriter: MergeReviewPromptWriter,
    private val reviewVerifier: ReviewVerifier,
    private val workspaceManager: WorkspaceManager,
    private val taskFixReader: TaskFixReader,
    private val taskReader: TaskReader,
    private val taskInquirer: TaskInquirer,
    private val decisionWriter: DecisionWriter,
    private val fixGuard: FixGuard,
    private val pullRequests: PullRequests,
    private val agentContainers: AgentContainers,
    private val pictureCollector: PictureCollector,
    private val pullRequestRepository: PullRequestRepository,
    // ade.mode=app에만 있다.
    private val goalPlanPromptWriter: ObjectProvider<GoalPlanPromptWriter>,
) {
    fun prepare(claimed: ClaimedTask, assignment: AgentAssignment): AgentJob {
        // 접수한 뒤에 서버를 다시 켜면 설정이 바뀌었을 수 있다.
        val repository: TargetRepository = projectCatalog.findFor(claimed.task)
            ?: throw TaskPreparationException(if (claimed.task.projectId == null) "설정(ade.repositories)에서 빠진 저장소입니다." else ProjectBlockedException.REASON)
        val fix: TaskFix? = taskFixReader.findCurrent(claimed.task)
        // Goal을 나누는 작업은 PR을 열지 않는다. 같은 이름의 branch로 연 PR이 있어도 이 작업의 것이 아니다.
        val isPlan: Boolean = claimed.task.kind == TaskKind.PLAN
        when {
            fix != null -> fixGuard.requireOpen(claimed.task)
            !isPlan -> pullRequests.find(claimed.task)?.let { throw PullRequestExistsException(it) }
        }
        val history: TaskHistory = taskReader.readHistory(claimed.task.id)
        val checkFailure: CheckFailure? = history.findCheckFailureBefore(claimed.attempt)
        val prompt: String = when {
            isPlan -> goalPlanPromptWriter.getObject().write(claimed.task, claimed.attempt)
            fix?.cause is FixCause.MergeReview -> mergeReviewPromptWriter.write(claimed.task, assignment.agent.profile, decisionWriter.write(claimed.task, history.inquiries))
            else -> {
                val consultation: Consultation = taskInquirer.consult(history, claimed.attempt)
                val decisions: String? = if (fix?.cause is FixCause.Findings) decisionWriter.write(claimed.task, consultation.answeredBefore) else null
                promptWriter.write(claimed.task, fix, checkFailure, consultation, decisions)
            }
        }
        val attached: AttachedPictures = pictureCollector.collect(claimed.task.repository, claimed.task.issueNumber, pullRequestRepository.find(claimed.task.id)?.number, prompt)
        agentContainers.prepare(repository.runtime, claimed.cancel)
        val workspace: Workspace = workspaceManager.prepare(claimed.task, fix, keepChanges = history.isWorkspaceKeptBefore(claimed.attempt), allowMovedBase = history.hasAskedBefore(claimed.attempt))
        if (fix?.cause is FixCause.MergeReview) {
            val checks: ReviewChecks = reviewVerifier.verify(claimed, repository, fix)
            val earlier: List<TaskFix> = taskFixReader.findAll(claimed.task.id).filter { it.number < fix.number }
            val results: String = mergeReviewPromptWriter.writeChecks(checks) + mergeReviewPromptWriter.writeEarlier(earlier, fix.headCommit)
            return AgentJob(claimed.attempt, assignment, workspace, repository.runtime, attached.describeAfter("$prompt\n$results"), claimed.cancel, pictures = attached.pictures)
        }
        // 충돌하는지는 작업 공간을 만들어 봐야 안다.
        val conflict: MergeConflict? = workspaceManager.findConflict(claimed.task)
        val resolvesConflict: Boolean = fix?.cause is FixCause.Conflict
        // 기준 branch가 또 바뀌어 충돌이 없어졌다. 시킬 것이 없는데 agent를 실행하지 않는다.
        if (resolvesConflict && conflict == null && !workspace.leavesConflict) throw FixDroppedException("이제 기준 브랜치와 충돌하지 않습니다.")
        val fullPrompt: String = when {
            conflict != null -> "$prompt\n${promptWriter.writeConflict(claimed.task, conflict, alone = resolvesConflict)}"
            workspace.leavesConflict -> "$prompt\n${promptWriter.writeLeftConflict(claimed.task)}"
            else -> prompt
        }
        return AgentJob(claimed.attempt, assignment, workspace, repository.runtime, attached.describeAfter(fullPrompt), claimed.cancel, pictures = attached.pictures)
    }
}
