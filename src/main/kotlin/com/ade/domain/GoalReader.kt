package com.ade.domain

import com.ade.ConditionalOnAppMode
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
    private val autoMergeReader: AutoMergeReader,
    private val mergeReviewerChooser: MergeReviewerChooser,
    private val taskSummaryReader: TaskSummaryReader,
    private val taskReader: TaskReader,
    private val waitReader: WaitReader,
    private val limits: GoalLimits,
) {
    // 새 것부터다.
    fun readAll(project: Project): List<GoalView> = goalRepository.findAll(project.id, MAX_GOALS).map { toView(project, it) }

    fun read(project: Project, id: GoalId): GoalView = toView(project, find(project, id))

    // 기다리는 작업마다 지금 실행되지 않는 이유. 차례만 기다리는 것은 나오지 않는다.
    fun readWaits(view: GoalView): Map<TaskId, TaskWait> = view.tasks
        .filter { it.status == TaskStatus.QUEUED }.distinctBy { it.id }.mapNotNull { task -> waitReader.find(taskReader.readHistory(task.id))?.let { task.id to it } }.toMap()

    // 프로젝트의 첫 화면에 보여 줄 것. 끝나지 않은 것은 모두, 끝난 것은 마지막 몇 개만이다.
    fun readBoard(project: Project): GoalBoard {
        val (ended: List<Goal>, ongoing: List<Goal>) = goalRepository.findAll(project.id, MAX_GOALS).partition { it.status.isEnded }
        val policy: AutoMergePolicy = autoMergeReader.readPolicy(project)
        return GoalBoard(
            ongoing.map { toView(project, it) }, ended.take(MAX_ENDED).map { toView(project, it) }, limits,
            // 한 번도 정하지 않은 프로젝트면 시작할 때 켠다(GoalAutoMerge). 리뷰를 맡길 에이전트가 없으면 켜지지 않는다.
            willMerge = policy.enabled || (autoMergeReader.turnsOnForGoals(project, policy) && mergeReviewerChooser.findProblem(project, policy) == null), isHalted = policy.haltedReason != null,
        )
    }

    // 여러 프로젝트에서 끝나지 않은 것. 오래된 것부터다.
    fun findOngoing(projects: List<Project>): List<Goal> = projects.map { it.id }.toSet().let { ids -> goalRepository.findUnended().filter { it.projectId in ids } }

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
            willMerge = autoMergeReader.readPolicy(project).enabled,
            instructions = goalRepository.findInstructions(goal.id),
        )
    }

    companion object {
        private const val MAX_GOALS = 20
        private const val MAX_ENDED = 5
    }
}

class GoalBoard(
    // 새 것부터다. 아래도 같다.
    val ongoing: List<GoalView>,
    val ended: List<GoalView>,
    // 새로 시작하는 Goal이 쓸 수 있는 양.
    val limits: GoalLimits,
    // 새로 시작하는 Goal의 PR을 서버가 스스로 병합할지.
    val willMerge: Boolean,
    // 병합한 뒤에 문제가 있어 서버가 자동 병합을 멈췄는지.
    val isHalted: Boolean,
)

// Goal 하나의 화면에 필요한 것.
class GoalDetail(
    val view: GoalView,
    val waits: Map<TaskId, TaskWait>,
    // 프로젝트를 멈췄거나 막혀 Goal이 움직이지 않는 이유(GoalAdvancer).
    val hold: ProjectHold?,
    // 지금 도는 agent가 마지막으로 한 일.
    val activities: Map<TaskId, AttemptActivity>,
    // 서버가 지금 실행하는 검증.
    val checks: Map<TaskId, CheckProgress>,
)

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
    // 도중에 더한 지시. 더한 차례다.
    val instructions: List<GoalInstruction>,
) {
    // 나누는 작업과, 이슈마다의 마지막 작업.
    val tasks: List<Task> get() = (rounds.map { it.plan } + issues.mapNotNull { it.task }).map { it.task }

    // 답을 기다리는 질문.
    val question: Inquiry? get() = questions.lastOrNull { it.status == InquiryStatus.OPEN }
}

// 지시 하나로 무엇을 했는지 센 것. 저장된 기록에서 세므로 따로 적지 않는다. 지시가 물은 것은 questions, 비용은 spentUsd에 있다.
class GoalResults(
    val issues: Int,
    val merged: Int,
    // merged 가운데 서버가 스스로 병합한 것.
    val mergedByServer: Int,
    // 사람이 답한 질문. 지시가 물은 것과 그 작업이 물은 것이다.
    val answers: Int,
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
