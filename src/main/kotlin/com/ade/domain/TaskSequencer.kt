package com.ade.domain

import com.ade.storage.GoalRepository
import com.ade.storage.PullRequestRepository
import com.ade.storage.TaskRepository
import org.springframework.stereotype.Component

// 이슈의 댓글로 맡긴 작업의 순서를 정한다. API는 작업의 id로 적지만 댓글은 이슈나 PR의 번호로 적는다("/ade #12, #13 뒤에").
@Component
class TaskSequencer(
    private val taskRepository: TaskRepository,
    private val pullRequestRepository: PullRequestRepository,
    private val goalRepository: GoalRepository,
) {
    // number가 가리키는 작업. issueNumber의 이슈 전체를 맡는 작업이 기다릴 것이다. 하나로 정할 수 없으면 짐작하지 않고 PriorTaskUnclearException이다.
    fun choose(repository: TargetRepository, issueNumber: Int, number: Int): TaskId {
        // GitHub는 이슈와 PR에 번호를 이어 매겨 겹치지 않는다.
        val found: List<Task> = taskRepository.findByPullRequest(repository.ref, number)?.let { listOf(it) } ?: taskRepository.findAll(repository.ref, number)
        val changes: List<Task> = found.filter { it.kind == TaskKind.CHANGE }
        if (found.any { it.kind == TaskKind.REVIEW }) throw PriorTaskUnclearException(PriorTaskProblem.OUTSIDE, number)
        if (goalRepository.isGoal(repository.ref, number) || (changes.isEmpty() && found.isNotEmpty())) throw PriorTaskUnclearException(PriorTaskProblem.GOAL, number)
        // 기준 branch가 다르면 병합돼도 이 작업에 들어오지 않는다.
        val reachable: List<Task> = changes.filter { it.baseBranch == repository.baseBranch }.ifEmpty { throw PriorTaskUnclearException(PriorTaskProblem.NOT_FOUND, number) }
        // 같은 이슈 전체를 맡은 작업은 기다릴 수 없다(TaskSubmitter). 나눠 맡긴 작업은 된다.
        val candidates: List<PriorTask> = withPullRequests(reachable.filterNot { it.issueNumber == issueNumber && it.scope == null }.ifEmpty { throw PriorTaskUnclearException(PriorTaskProblem.SAME_ISSUE, number) })
        val unfinished: List<PriorTask> = candidates.filter { prior -> !prior.isDone && !(prior.isStopped && candidates.any { replaces(it, prior) }) }
        if (unfinished.size > 1) throw PriorTaskUnclearException(PriorTaskProblem.AMBIGUOUS, number)
        return (unfinished.singleOrNull() ?: candidates.last { it.isDone }).task.id
    }

    // 멈춘 작업(stopped)의 일을 other가 대신 맡았는지. 옛 작업을 retry했을 수 있어, 만든 때가 아니라 상태가 바뀐 때로 앞뒤를 가린다.
    // 이슈 전체를 맡긴 것과 나눠 맡긴 것도 서로를 대신한다. 다만 나눈 일 하나가 멈춘 뒤에 전체를 맡긴 것도 멈췄으면, 나눈 일은 아직 남은 것이다.
    private fun replaces(other: PriorTask, stopped: PriorTask): Boolean {
        val scope: String? = stopped.task.scope
        val overlaps: Boolean = other.task.scope == scope || scope == null || (other.task.scope == null && !other.isStopped)
        val active: Boolean = !other.isDone && !other.isStopped
        return overlaps && (active || other.task.updatedAt.isAfter(stopped.task.updatedAt))
    }

    // 같은 이슈와 범위를 맡았다가 멈춘 작업을 기다리던 작업들이 이 작업을 기다리게 하고, 그 작업들을 돌려준다. 기다리다 취소한 것도 다시 맡길 수 있어 함께 바꾼다. 멈춘 작업과 함께 기다리던 다른 작업은 그대로 기다린다.
    // 사람이 새로 맡기거나 다시 맡길 때만 부른다. PR이 닫혔다고 스스로 옮기지 않는다. 나란히 맡긴 것은 같은 일이 아닐 수 있고, 닫은 PR을 다시 열어 병합할 수도 있다. 그때는 멈춘 것을 사람에게 보인다(Turn.BLOCKS, GoalProgressReader).
    // 이 작업도 그 작업들을 기다리고 있으면 서로를 기다리게 되므로 바꾸지 않고 null이다. 이 작업을 QUEUED로 저장하는 트랜잭션 안에서 부른다.
    fun follow(task: Task): List<Task>? {
        val stopped: List<TaskId> = findStopped(task)
        val waiting: List<Task> = findFollowers(task, stopped) ?: return null
        if (waiting.isNotEmpty()) taskRepository.changePrior(waiting.map { it.id }, stopped, task.id)
        return waiting
    }

    // follow가 이 작업을 기다리게 할 작업들. 바꾸지 않고 찾기만 한다.
    fun findFollowers(task: Task): List<Task>? = findFollowers(task, findStopped(task))

    private fun findFollowers(task: Task, stopped: List<TaskId>): List<Task>? {
        val waiting: List<Task> = taskRepository.findWaitingFor(stopped)
        if (waiting.isEmpty()) return waiting
        // 이 작업과, 거슬러 올라가 만나는 앞의 작업 모두. 앞의 작업도 저마다 여럿을 기다릴 수 있다.
        val ahead: MutableSet<TaskId> = mutableSetOf(task.id)
        var next: List<TaskId> = task.after
        // 이미 본 것은 다시 보지 않아, 돌고 도는 것이 있어도 멈춘다.
        while (next.isNotEmpty()) next = taskRepository.findAll(next.filter { ahead.add(it) }).flatMap { it.after }.filter { it !in ahead }
        return waiting.takeIf { it.none { follower -> follower.id in ahead } }
    }

    // 같은 이슈와 범위를 맡았다가 멈춘 작업들.
    private fun findStopped(task: Task): List<TaskId> =
        withPullRequests(taskRepository.findAll(task.repository, task.issueNumber).filter { it.id != task.id && isSameWork(it, task) }).filter { it.isStopped }.map { it.task.id }

    // 접수할 때 requested를 기다리게 한 작업이 지금 actual을 기다리는지. 적은 차례는 보지 않고, follow가 바꿨어도 같은 순서로 본다.
    fun isSameOrder(requested: List<TaskId>, actual: List<TaskId>): Boolean {
        val gone: Set<TaskId> = requested.toSet() - actual.toSet()
        val added: Set<TaskId> = actual.toSet() - requested.toSet()
        if (gone.isEmpty()) return added.isEmpty()
        val old: List<Task> = taskRepository.findAll(gone.toList())
        // 멈춘 것을 대신한 작업을 처음부터 함께 적었을 수 있어, 새로 더해진 것만 보지 않는다.
        val current: List<Task> = taskRepository.findAll(actual)
        return old.size == gone.size && withPullRequests(old).all { it.isStopped } && old.all { stopped -> current.any { isSameWork(stopped, it) } } &&
            current.filter { it.id in added }.all { new -> old.any { isSameWork(it, new) } }
    }

    private fun isSameWork(one: Task, other: Task): Boolean =
        one.repository.key == other.repository.key && one.issueNumber == other.issueNumber && one.scope == other.scope && one.baseBranch == other.baseBranch

    private fun withPullRequests(tasks: List<Task>): List<PriorTask> {
        val pullRequests: Map<TaskId, PullRequest> = pullRequestRepository.findAll(tasks.map { it.id }).associateBy { it.taskId }
        return tasks.map { PriorTask(it, pullRequests[it.id]?.state) }
    }
}
