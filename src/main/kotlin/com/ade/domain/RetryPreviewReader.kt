package com.ade.domain

import com.ade.storage.GoalRepository
import com.ade.storage.PullRequestRepository
import com.ade.storage.TaskRepository
import java.math.BigDecimal
import org.springframework.beans.factory.ObjectProvider
import org.springframework.stereotype.Component

// 멈춘 작업을 지금 다시 맡기면(TaskRetrier) 어떻게 될지 읽는다. 바꾸지 않는다.
// 실제로 할 때와 같은 판정을 쓴다. 어디서부터 할지는 TaskClaimer와 TaskPreparer, 뒤의 작업은 TaskSequencer, 금액은 TaskBudget이다.
@Component
class RetryPreviewReader(
    private val taskRepository: TaskRepository,
    private val pullRequestRepository: PullRequestRepository,
    private val taskSequencer: TaskSequencer,
    private val taskBudgetPolicy: TaskBudgetPolicy,
    private val goalRepository: GoalRepository,
    private val goalGate: GoalGate,
    private val goalSpending: GoalSpending,
    private val taskFixReader: TaskFixReader,
    private val agentReader: AgentReader,
    private val workOverlaps: WorkOverlaps,
    // worker를 끈 서버에는 없다. 작업 공간이 남아 있는지 알 수 없다.
    private val workspaceManager: ObjectProvider<WorkspaceManager>,
) {
    // 실패했거나 취소한 작업이 아니면 null이다. 다시 맡길 수 있는지는 보지 않는다.
    fun find(history: TaskHistory): RetryPreview? {
        val task: Task = history.task
        if (task.status != TaskStatus.FAILED && task.status != TaskStatus.CANCELED) return null
        val goal: Goal? = task.goalId?.let { goalRepository.find(it) }
        val leavesGoal: Boolean = task.goalId != null && task.kind != TaskKind.PLAN && (goal == null || goal.status.isEnded)
        // 상한을 따를 Goal. 사람이 PR에 댓글로 시킨 일은 따르지 않는다.
        val limiting: Goal? = goal?.takeUnless { it.status.isEnded || goalGate.isAsked(task) }
        val start: RetryStart = findStart(history)
        // 다시 맡기면 쓴 금액을 새로 세므로 아직 쓴 것이 없는 것과 같다.
        fun budgetWith(goalRemainingUsd: BigDecimal?) = TaskBudget(taskBudgetPolicy.limitUsd, BigDecimal.ZERO, goalRemainingUsd)
        val usableUsd: BigDecimal = budgetWith(limiting?.let { goalSpending.remainingUsd(it) }).usableUsd
        val agents: List<RegisteredAgent> = agentReader.findAllFor(task)
        return RetryPreview(
            limitUsd = taskBudgetPolicy.limitUsd,
            usableUsd = usableUsd,
            isLimitedByGoal = usableUsd < budgetWith(null).usableUsd,
            runLimitUsd = agents.maxOfOrNull { it.profile.budgetUsd }?.takeIf { it < usableUsd },
            // 읽기만 하는 에이전트에 맡긴 것이면 꺼낼 때 실패한다(TaskClaimer).
            refusedAgent = if (agents.isEmpty() && agentReader.isRegistered(task)) agentReader.nameOf(task) else null,
            isAgentMissing = !agentReader.isRegistered(task),
            start = start,
            followers = findFollowers(task),
            leavesGoal = leavesGoal,
            after = findPrior(task),
            others = workOverlaps.findOthers(task),
            // agent를 실행하지 않으면 금액이 남지 않은 Goal의 것도 꺼낸다.
            waitsForGoal = limiting != null && (if (start.keepsResult) goalGate.findStop(limiting.id) else goalGate.findHold(limiting.id)) != null,
        )
    }

    private fun findStart(history: TaskHistory): RetryStart {
        val task: Task = history.task
        val last: AttemptRecord? = history.attempts.lastOrNull()
        val fix: TaskFix? = taskFixReader.findCurrent(task)
        // 1분마다 읽어 둔 것이라 조금 늦을 수 있다. 시작할 때 GitHub에서 다시 본다.
        val isMoved: Boolean = fix != null && pullRequestRepository.find(task.id)?.headCommit?.let { it != fix.headCommit } == true
        val fallback: RetryStart = if (isMoved) RetryStart.MOVED else RetryStart.ANEW
        val hasResult: Boolean = last?.isReusableFor(task) == true
        if (!hasResult && !history.isWorkspaceKept) return fallback
        val workspaces: WorkspaceManager = workspaceManager.ifAvailable ?: return RetryStart.UNKNOWN
        // 묻기 전에 취소했다. Goal을 나누는 일과 병합 전 리뷰는 사람에게 묻지 않는다(RunNextTask).
        val asks: Boolean = task.kind != TaskKind.PLAN && fix?.cause !is FixCause.MergeReview && AgentQuestion.isIn(last?.finalResponse)
        return when {
            workspaces.hasResult(task, last) -> when {
                asks -> RetryStart.QUESTION
                // 더해진 commit이 이 결과를 push한 것일 수도 있다. push하지 못했다고 끝났어도 GitHub는 받았을 수 있다.
                isMoved && fix?.cause !is FixCause.MergeReview -> RetryStart.UNKNOWN
                else -> RetryStart.RESULT
            }
            isMoved -> RetryStart.MOVED
            history.isWorkspaceKept && workspaces.exists(task) -> RetryStart.CHANGES
            else -> RetryStart.ANEW
        }
    }

    private fun findPrior(task: Task): PriorTask? {
        val prior: Task = task.after?.let { taskRepository.find(it) } ?: return null
        return PriorTask(prior, pullRequestRepository.find(prior.id)?.state).takeUnless { it.isDone }
    }

    // 취소하거나 실패한 것은 다시 맡겨야 기다리므로 뺀다.
    private fun findFollowers(task: Task): List<RetryFollower> {
        val waiting: List<RetryFollower> = taskRepository.findWaitingFor(listOf(task.id)).map { RetryFollower(it, moves = false) }
        val moving: List<RetryFollower> = taskSequencer.findFollowers(task).orEmpty().map { RetryFollower(it, moves = true) }
        return (waiting + moving).filter { it.task.status == TaskStatus.QUEUED }
    }
}

// 멈춘 작업을 지금 다시 맡기면 어떻게 되는지.
class RetryPreview(
    // 작업 하나에 쓰는 금액의 상한. 앞에서 쓴 것과 상관없이 새로 센다.
    val limitUsd: BigDecimal,
    // 다시 맡기면 쓸 수 있는 금액. 속한 Goal에 남은 금액이 상한보다 적으면 그것이고, 이미 넘었으면 0보다 작다.
    val usableUsd: BigDecimal,
    // 속한 Goal에 남은 금액이 작업의 상한보다 적다.
    val isLimitedByGoal: Boolean,
    // 에이전트가 한 번 실행할 때 쓰는 상한. 이어 맡을 에이전트가 있으면 그 가운데 큰 것이다. 위의 금액보다 적을 때만 있다.
    val runLimitUsd: BigDecimal?,
    // 코드를 고칠 도구가 없어 다시 맡겨도 실행할 수 없는 에이전트.
    val refusedAgent: String?,
    // 맡을 에이전트가 등록되어 있지 않다. 등록할 때까지 기다린다.
    val isAgentMissing: Boolean,
    val start: RetryStart,
    // 이 작업이 끝나기를 기다리게 될 작업.
    val followers: List<RetryFollower>,
    // 먼저 끝나야 하는데 아직 끝나지 않은 작업. 이 작업이 기다리던 것이다.
    val after: PriorTask?,
    // 같은 이슈에 맡긴 다른 일. 다시 맡기면 같은 일을 두 번 할 수 있다.
    val others: List<WorkOverlap>,
    // 속한 Goal이 끝났다. 거기서 빠져 따로 맡긴 작업이 된다.
    val leavesGoal: Boolean,
    // 속한 Goal이 상한에 닿았다. 더 하기로 할 때까지 시작하지 않는다.
    val waitsForGoal: Boolean,
)

// 다시 맡긴 작업을 어디서부터 하는지. 시작하기 전에 작업 공간이 지워지면 처음부터 한다.
enum class RetryStart {
    // agent가 끝낸 결과가 남아 있다. agent를 실행하지 않고 그 뒤의 일부터 한다.
    RESULT,

    // agent가 끝내며 물은 것이 남아 있다. agent를 실행하지 않고 사람에게 묻는다.
    QUESTION,

    // 고치려던 PR에 다른 commit이 더해졌다. agent를 실행하지 않고 고치기를 그만둔다.
    MOVED,

    // 앞의 시도가 고친 파일이 남아 있어 agent가 이어서 고친다. 그사이 기준 branch나 PR이 바뀌었으면 쓰지 못한다.
    CHANGES,

    // agent를 처음부터 실행한다.
    ANEW,

    // 이 서버는 작업을 실행하지 않아 남은 것이 있는지 모른다.
    UNKNOWN;

    // agent를 실행하지 않아 에이전트의 도구나 금액을 보지 않는다. 고치기를 그만두는 것(MOVED)은 그것을 본 뒤에 안다.
    val keepsResult: Boolean get() = this == RESULT || this == QUESTION
}

class RetryFollower(
    val task: Task,
    // 지금은 같은 일을 맡았다가 멈춘 다른 작업을 기다린다. 다시 맡기면 이 작업을 기다린다.
    val moves: Boolean,
)
