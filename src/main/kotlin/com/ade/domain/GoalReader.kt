package com.ade.domain

import com.ade.ConditionalOnAppMode
import com.ade.storage.AutoMergeRepository
import com.ade.storage.GoalRepository
import java.math.BigDecimal
import org.springframework.stereotype.Component

// 화면과 API에 보여 줄 Goal을 읽는다.
@Component
@ConditionalOnAppMode
class GoalReader(
    private val goalRepository: GoalRepository,
    private val goalProgressReader: GoalProgressReader,
    private val goalQuestions: GoalQuestions,
    private val goalSpending: GoalSpending,
    private val autoMergeRepository: AutoMergeRepository,
    private val taskSummaryReader: TaskSummaryReader,
) {
    // 새 것부터다.
    fun readAll(project: Project): List<GoalView> = goalRepository.findAll(project.id, MAX_GOALS).map { toView(project, it) }

    fun read(project: Project, id: GoalId): GoalView = toView(project, find(project, id))

    // 다른 프로젝트의 것이면 없는 것과 같다.
    fun find(project: Project, id: GoalId): Goal = goalRepository.find(id)?.takeIf { it.projectId == project.id } ?: throw GoalNotFoundException()

    private fun toView(project: Project, goal: Goal): GoalView {
        val rounds: List<GoalRound> = goalRepository.findRounds(goal.id)
        val issues: List<GoalIssueProgress> = goalProgressReader.read(goal)
        val summaries: Map<TaskId, TaskSummary> = taskSummaryReader.readAll((rounds.map { it.taskId } + issues.mapNotNull { it.task?.id }).distinct()).associateBy { it.task.id }
        return GoalView(
            goal = goal,
            project = project,
            rounds = rounds.map { GoalRoundView(it, summaries.getValue(it.taskId)) },
            issues = issues.map { GoalIssueView(it, it.task?.let { task -> summaries.getValue(task.id) }) },
            spentUsd = goalSpending.spentUsd(goal.id),
            questions = goalQuestions.findInquiries(goal.id),
            results = goalRepository.countResults(goal.id),
            willMerge = autoMergeRepository.findPolicy(project.id).enabled,
        )
    }

    companion object {
        private const val MAX_GOALS = 20
    }
}

class GoalView(
    val goal: Goal,
    val project: Project,
    // 바퀴의 순서다.
    val rounds: List<GoalRoundView>,
    // 만든 차례다. 앞 바퀴의 것도 든다.
    val issues: List<GoalIssueView>,
    // 추정이다. 얼마를 썼는지 모르는 실행은 상한만큼 쓴 것으로 센다.
    val spentUsd: BigDecimal,
    // 물은 차례다. 답한 것과 거둔 것도 든다.
    val questions: List<Inquiry>,
    val results: GoalResults,
    // 서버가 Goal의 PR을 스스로 병합하는지. 아니면 사람이 병합해야 나아간다.
    val willMerge: Boolean,
) {
    // 답을 기다리는 질문.
    val question: Inquiry? get() = questions.lastOrNull { it.status == InquiryStatus.OPEN }
}

// 지시 하나로 무엇을 했는지 센 것. 저장된 기록에서 세므로 따로 적지 않는다. 물은 것은 questions, 비용은 spentUsd에 있다.
class GoalResults(
    val issues: Int,
    val merged: Int,
    // merged 가운데 서버가 스스로 병합한 것.
    val mergedByServer: Int,
    // 사람이 PR의 댓글로 시킨 횟수.
    val requests: Int,
    // 실패하거나 끊긴 agent 실행.
    val failedAttempts: Int,
)

class GoalRoundView(
    val round: GoalRound,
    // 나누는 작업.
    val plan: TaskSummary,
)

class GoalIssueView(
    val progress: GoalIssueProgress,
    // 그 이슈의 마지막 작업. 단계(TaskStage)와 PR이 있다. 아직 맡기지 않았으면 없다.
    val task: TaskSummary?,
)
