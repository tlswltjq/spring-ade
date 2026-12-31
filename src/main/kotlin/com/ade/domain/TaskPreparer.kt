package com.ade.domain

import com.ade.ConditionalOnWorker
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
    // 아래의 둘은 ade.mode=app에만 있다.
    private val goalPlanPromptWriter: ObjectProvider<GoalPlanPromptWriter>,
    private val findingPromptWriter: ObjectProvider<FindingPromptWriter>,
) {
    fun prepare(claimed: ClaimedTask, assignment: AgentAssignment): AgentJob {
        // 접수한 뒤에 서버를 다시 켜면 설정이 바뀌었을 수 있다.
        val repository: TargetRepository = projectCatalog.findFor(claimed.task)
            ?: throw TaskPreparationException(if (claimed.task.projectId == null) "설정(ade.repositories)에서 빠진 저장소입니다." else ProjectBlockedException.REASON)
        val fix: TaskFix? = taskFixReader.findCurrent(claimed.task)
        // Goal을 나누는 작업은 PR을 열지 않는다. 같은 이름의 branch로 연 PR이 있어도 이 작업의 것이 아니다.
        val isPlan: Boolean = claimed.task.kind == TaskKind.PLAN
        // 밖에서 연 PR은 리뷰만 한다. 그 코드를 서버에서 실행하지 않는다.
        val isOutside: Boolean = claimed.task.kind == TaskKind.REVIEW
        check(!isOutside || fix?.cause is FixCause.MergeReview) { "밖에서 연 PR에는 리뷰 말고 할 일이 없습니다: ${claimed.task.id.value}" }
        // 지금의 기준 branch와 견주게 된다. 그대로 하면 옛 기준 branch의 판정으로 적힌다.
        if (isOutside && (fix?.cause as? FixCause.MergeReview)?.isAgainst(claimed.task) != true) throw FixDroppedException("기다리는 사이에 기준 브랜치가 바뀌어 리뷰하지 않았습니다.")
        when {
            fix != null -> fixGuard.requireOpen(claimed.task, fix)
            !isPlan -> pullRequests.find(claimed.task)?.let { throw PullRequestExistsException(it) }
        }
        val history: TaskHistory = taskReader.readHistory(claimed.task.id)
        val checkFailure: CheckFailure? = history.findCheckFailureBefore(claimed.attempt)
        val findings: String? = if (isPlan) null else findingPromptWriter.ifAvailable?.write(claimed.task, isReview = fix?.cause is FixCause.MergeReview)
        val review = when {
            isOutside -> mergeReviewPromptWriter.writeOutside(claimed.task, checkNotNull(fix).headCommit, assignment.agent.profile, decisionWriter.writeOutside(claimed.task, history.inquiries), findings)
            fix?.cause is FixCause.MergeReview -> mergeReviewPromptWriter.write(claimed.task, assignment.agent.profile, decisionWriter.write(claimed.task, history.inquiries), findings)
            else -> null
        }
        val prompt = when {
            review != null -> review.prompt
            isPlan -> goalPlanPromptWriter.getObject().write(claimed.task, claimed.attempt)
            else -> {
                val consultation: Consultation = taskInquirer.consult(history, claimed.attempt)
                val decisions: String? = if (fix?.cause is FixCause.Findings) decisionWriter.write(claimed.task, consultation.answeredBefore) else null
                promptWriter.write(claimed.task, fix, checkFailure, consultation, decisions, findings)
            }
        }
        agentContainers.prepare(repository.runtime, claimed.cancel)
        val workspace: Workspace = workspaceManager.prepare(claimed.task, fix, keepChanges = history.isWorkspaceKeptBefore(claimed.attempt), allowMovedBase = history.hasAskedBefore(claimed.attempt))
        val reviewing: FixCause.MergeReview? = fix?.cause as? FixCause.MergeReview
        if (reviewing != null) {
            val checks: ReviewChecks = if (isOutside) reviewVerifier.skipOutside(claimed) else reviewVerifier.verify(claimed, repository, fix)
            // 다른 기준 branch와 견준 지적은 지금의 것이 아니다. ADE가 연 PR은 모두 같다.
            val earlier: List<TaskFix> = taskFixReader.findAll(claimed.task.id).filter { it.number < fix.number && (it.cause !is FixCause.MergeReview || it.cause.isAgainst(claimed.task)) }
            val results: String = mergeReviewPromptWriter.writeChecks(checks) + mergeReviewPromptWriter.writeEarlier(earlier, fix.headCommit, isOutside)
            val deep: String = reviewing.deepFor?.let { mergeReviewPromptWriter.writeDeep(it, first = earlier.lastOrNull { review -> review.result == FixResult.APPROVED }) }.orEmpty()
            val context = "\n$results$deep"
            return AgentJob(claimed.attempt, assignment, workspace, repository.runtime, prompt + context, claimed.cancel, reviewParts = checkNotNull(review).parts.map { it + context })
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
        return AgentJob(claimed.attempt, assignment, workspace, repository.runtime, fullPrompt, claimed.cancel)
    }
}
