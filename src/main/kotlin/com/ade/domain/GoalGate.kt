package com.ade.domain

import com.ade.storage.GoalRepository
import org.springframework.stereotype.Component

// 작업이 속한 Goal이 지금 그 일을 하게 하는지 본다. 접수할 때가 아니라 하기 직전에 묻는다(ProjectGate). 기다리는 작업을 찾는 SQL의 조건(TaskSql.READY)과 같아야 한다.
// 잠그는 것은 부르는 쪽이 연 트랜잭션에서 작업과 프로젝트를 잠근 뒤에 한다. Goal을 멈추는 쪽은 그것을 기다렸다가 새로 시작한 것까지 취소한다.
@Component
class GoalGate(
    private val goalRepository: GoalRepository,
    private val goalSpending: GoalSpending,
    private val taskFixReader: TaskFixReader,
) {
    // 기다리는 작업을 시작할 수 없는 이유. 시작해도 되면 null이다.
    fun findHold(waiting: Task): GoalHold? = goalOf(waiting)?.let { findHold(it, waiting.kind) }

    // 기다리는 작업이 상한을 따를 Goal. 따르지 않으면 null이다.
    fun findLimiting(waiting: Task): Goal? = goalOf(waiting)?.let { goalRepository.find(it) }

    // Goal이 끝났거나 멈췄거나, 상한에 닿았거나, 새 시도에 쓸 금액이 없으면 그 이유. 실행 중인 시도가 끝나면 금액이 다시 남을 수 있다.
    fun findHold(id: GoalId, kind: TaskKind = TaskKind.CHANGE): GoalHold? {
        val goal: Goal? = goalRepository.find(id)
        return holdOf(goal, kind) ?: if (goal != null && goalSpending.isExhausted(goal)) GoalHold.LIMITED else null
    }

    // 위와 같되 금액은 보지 않는다. 돈이 들지 않는 일에 쓴다.
    fun findStop(id: GoalId): GoalHold? = holdOf(goalRepository.find(id), TaskKind.CHANGE)

    // 지시가 바뀌어 하지 않기로 한 이슈의 작업인지. 사람이 PR을 다시 열어도 서버가 병합하지는 않는다.
    fun isWithdrawn(task: Task): Boolean = task.goalId?.let { goalRepository.findIssues(it) }.orEmpty().any { it.status == GoalIssueStatus.WITHDRAWN && it.issue.number == task.issueNumber }

    // 위와 같되 잠그고 본다. 부르는 쪽의 트랜잭션이 끝날 때까지 Goal이 바뀌지 않는다.
    fun lockStop(id: GoalId, kind: TaskKind = TaskKind.CHANGE): GoalHold? = holdOf(goalRepository.lock(id), kind)

    // 기다리는 작업을 꺼내려고 잠근다. 시작할 수 없으면 Stopped다.
    fun lock(waiting: Task): GoalClaim {
        val id: GoalId = goalOf(waiting) ?: return GoalClaim.Free
        val goal: Goal? = goalRepository.lock(id)
        return if (goal == null || holdOf(goal, waiting.kind) != null) GoalClaim.Stopped else GoalClaim.Ready(goal)
    }

    // Goal을 이슈로 나누는 작업을 다시 해도 쓸 곳이 없는지. 지난 바퀴를 다시 나누면 이미 나눈 이슈와 겹친다. 나누는 작업이 아니면 false다.
    fun isPlanOver(task: Task): Boolean = task.kind == TaskKind.PLAN && isPlanOver(task, task.goalId?.let { goalRepository.find(it) })

    // 위와 같되 이미 읽었거나 잠근 Goal로 본다.
    fun isPlanOver(task: Task, goal: Goal?): Boolean =
        task.kind == TaskKind.PLAN && (goal == null || goal.status.isEnded || goalRepository.findRound(task.id)?.let { it.awaitsPlan && it.number == goal.round } != true)

    // 기다리는 작업이 할 일이 사람이 PR에 댓글로 시킨 것인지. Goal의 상한이나 멈춤을 따르지 않는다. 쓴 금액은 Goal의 것으로 센다.
    fun isAsked(waiting: Task): Boolean = taskFixReader.findCurrent(waiting)?.cause is FixCause.ReviewRequest

    private fun goalOf(waiting: Task): GoalId? = waiting.goalId?.takeUnless { isAsked(waiting) }

    private fun holdOf(goal: Goal?, kind: TaskKind): GoalHold? = when {
        goal == null || goal.status.isEnded -> GoalHold.ENDED
        !goal.status.isRunnable -> GoalHold.LIMITED
        // 바뀐 지시에 맞추는 것이 나누는 작업이다.
        goal.revisingSince != null && kind != TaskKind.PLAN -> GoalHold.REVISING
        else -> null
    }
}

// 꺼내려고 잠근 Goal.
sealed interface GoalClaim {
    // Goal의 것이 아니거나, 사람이 시켜 Goal을 따르지 않는다.
    data object Free : GoalClaim

    data object Stopped : GoalClaim

    class Ready(val goal: Goal) : GoalClaim
}

// Goal 때문에 일을 시작하지 않는 이유.
enum class GoalHold {
    // 상한에 닿아, 더 할지 사람의 답을 기다린다.
    LIMITED,

    // 끝났거나 사람이 멈췄다.
    ENDED,

    // 사람이 지시를 바꿔, 하던 것을 이어 갈지 다시 정하고 있다. 정하면 저절로 풀린다.
    REVISING,
}
