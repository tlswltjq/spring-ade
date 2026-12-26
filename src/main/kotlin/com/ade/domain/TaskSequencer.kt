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
        val found: List<Task> = taskRepository.findByPullRequest(repository.name, number)?.let { listOf(it) } ?: taskRepository.findAll(repository.name, number)
        // 기준 branch가 다르면 병합돼도 이 작업에 들어오지 않는다.
        val reachable: List<Task> = found.filter { it.baseBranch == repository.baseBranch }.ifEmpty { throw PriorTaskUnclearException(PriorTaskProblem.NOT_FOUND) }
        // 같은 이슈 전체를 맡은 작업은 기다릴 수 없다(TaskSubmitter). 나눠 맡긴 작업은 된다.
        val candidates: List<PriorTask> = withPullRequests(reachable.filterNot { it.issueNumber == issueNumber && it.scope == null }.ifEmpty { throw PriorTaskUnclearException(PriorTaskProblem.SAME_ISSUE) })
        val chosen: Task = chooseOne(candidates).task
        if (waitsForStopped(chosen, issueNumber)) throw PriorTaskUnclearException(PriorTaskProblem.CIRCULAR)
        return chosen.id
    }

    // 실패한 뒤 다시 맡겼으면 새것만 본다. 나눠 맡긴 작업은 범위마다 따로 본다.
    private fun chooseOne(candidates: List<PriorTask>): PriorTask {
        val latest: List<PriorTask> = candidates.groupBy { it.task.scope }.values.flatMap { sameScope -> sameScope.filter { !it.isDone && !it.isStopped }.ifEmpty { listOf(sameScope.last()) } }
        val unfinished: List<PriorTask> = latest.filter { !it.isDone }
        if (unfinished.size > 1) throw PriorTaskUnclearException(PriorTaskProblem.AMBIGUOUS)
        return unfinished.singleOrNull() ?: latest.last()
    }

    // 이 이슈의 멈춘 작업을 기다리는 것이 앞에 있는지. follow가 그것을 새 작업의 뒤로 옮기면 서로를 기다리게 된다.
    private fun waitsForStopped(prior: Task, issueNumber: Int): Boolean =
        generateSequence(prior) { task -> task.after?.let { taskRepository.find(it) } }
            .any { it.issueNumber == issueNumber && it.scope == null && withPullRequests(listOf(it)).single().isStopped }

    // 같은 이슈를 맡았다가 멈춘 작업을 기다리던 작업들이 이 작업을 기다리게 하고, 그 작업들을 돌려준다. 이 작업을 접수하는 트랜잭션 안에서 부른다.
    fun follow(task: Task): List<Task> {
        val before: List<Task> = taskRepository.findAll(task.repo, task.issueNumber).filter { it.id != task.id && it.scope == task.scope && it.baseBranch == task.baseBranch }
        val stopped: List<TaskId> = withPullRequests(before).filter { it.isStopped }.map { it.task.id }
        if (stopped.isEmpty()) return emptyList()
        return taskRepository.findWaitingFor(stopped).also { if (it.isNotEmpty()) taskRepository.changePrior(it.map { waiting -> waiting.id }, task.id) }
    }

    private fun withPullRequests(tasks: List<Task>): List<PriorTask> {
        val pullRequests: Map<TaskId, PullRequest> = pullRequestRepository.findAll(tasks.map { it.id }).associateBy { it.taskId }
        return tasks.map { PriorTask(it, pullRequests[it.id]?.state) }
    }
}
