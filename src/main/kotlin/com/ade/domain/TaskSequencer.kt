package com.ade.domain

import com.ade.storage.PullRequestRepository
import com.ade.storage.TaskRepository
import org.springframework.stereotype.Component

// 이슈의 댓글로 맡긴 작업의 순서를 정한다. API는 작업의 id로 적지만 댓글은 이슈나 PR의 번호로 적는다("/ade #12 뒤에").
@Component
class TaskSequencer(
    private val taskRepository: TaskRepository,
    private val pullRequestRepository: PullRequestRepository,
) {
    // number가 가리키는 작업. issueNumber의 이슈 전체를 맡는 작업이 기다릴 것이다. 하나로 정할 수 없으면 짐작하지 않고 PriorTaskUnclearException이다.
    fun choose(repository: TargetRepository, issueNumber: Int, number: Int): TaskId {
        // GitHub는 이슈와 PR에 번호를 이어 매겨 겹치지 않는다.
        val found: List<Task> = taskRepository.findByPullRequest(repository.ref, number)?.let { listOf(it) } ?: taskRepository.findAll(repository.ref, number)
        // 기준 branch가 다르면 병합돼도 이 작업에 들어오지 않는다.
        val reachable: List<Task> = found.filter { it.baseBranch == repository.baseBranch }.ifEmpty { throw PriorTaskUnclearException(PriorTaskProblem.NOT_FOUND) }
        // 같은 이슈 전체를 맡은 작업은 기다릴 수 없다(TaskSubmitter). 나눠 맡긴 작업은 된다.
        val candidates: List<PriorTask> = withPullRequests(reachable.filterNot { it.issueNumber == issueNumber && it.scope == null }.ifEmpty { throw PriorTaskUnclearException(PriorTaskProblem.SAME_ISSUE) })
        val unfinished: List<PriorTask> = candidates.filter { prior -> !prior.isDone && !(prior.isStopped && candidates.any { replaces(it, prior) }) }
        if (unfinished.size > 1) throw PriorTaskUnclearException(PriorTaskProblem.AMBIGUOUS)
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

    // 같은 이슈와 범위를 맡았다가 멈춘 작업을 기다리던 작업들이 이 작업을 기다리게 하고, 그 작업들을 돌려준다. 기다리다 취소한 것도 다시 맡길 수 있어 함께 바꾼다.
    // 이 작업도 그 작업들을 기다리고 있으면 서로를 기다리게 되므로 바꾸지 않고 null이다. 이 작업을 QUEUED로 저장하는 트랜잭션 안에서 부른다.
    fun follow(task: Task): List<Task>? {
        val waiting: List<Task> = findFollowers(task) ?: return null
        if (waiting.isNotEmpty()) taskRepository.changePrior(waiting.map { it.id }, task.id)
        return waiting
    }

    // follow가 이 작업을 기다리게 할 작업들. 바꾸지 않고 찾기만 한다.
    fun findFollowers(task: Task): List<Task>? {
        val stopped: List<Task> = withPullRequests(taskRepository.findAll(task.repository, task.issueNumber).filter { it.id != task.id && isSameWork(it, task) }).filter { it.isStopped }.map { it.task }
        val waiting: List<Task> = if (stopped.isEmpty()) emptyList() else taskRepository.findWaitingFor(stopped.map { it.id })
        if (waiting.isEmpty()) return waiting
        val ahead: MutableSet<TaskId> = mutableSetOf()
        var next: Task? = task
        // 이미 돌고 도는 것이 있어도 멈춘다.
        while (next != null && ahead.add(next.id)) next = next.after?.let { taskRepository.find(it) }
        return waiting.takeIf { it.none { follower -> follower.id in ahead } }
    }

    // 접수할 때 requested를 기다리게 한 작업이 지금 actual을 기다리는지. follow가 바꿨어도 같은 순서로 본다.
    fun isSameOrder(requested: TaskId?, actual: TaskId?): Boolean {
        if (requested == actual) return true
        val old: Task = requested?.let { taskRepository.find(it) } ?: return false
        val new: Task = actual?.let { taskRepository.find(it) } ?: return false
        return isSameWork(old, new) && withPullRequests(listOf(old)).single().isStopped
    }

    private fun isSameWork(one: Task, other: Task): Boolean =
        one.repository.key == other.repository.key && one.issueNumber == other.issueNumber && one.scope == other.scope && one.baseBranch == other.baseBranch

    private fun withPullRequests(tasks: List<Task>): List<PriorTask> {
        val pullRequests: Map<TaskId, PullRequest> = pullRequestRepository.findAll(tasks.map { it.id }).associateBy { it.taskId }
        return tasks.map { PriorTask(it, pullRequests[it.id]?.state) }
    }
}
