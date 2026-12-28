package com.ade.domain

import com.ade.storage.PullRequestRepository
import com.ade.storage.TaskBoardRepository
import com.ade.storage.TaskRepository
import org.springframework.stereotype.Component

// 먼저 끝나야 할 작업을 읽고, 기다리는 작업을 막고 있는 작업을 찾는다. 앞의 작업도 다른 작업을 기다리면 그 앞을 따라간다.
@Component
class PriorTaskReader(
    private val taskRepository: TaskRepository,
    private val pullRequestRepository: PullRequestRepository,
    private val taskBoardRepository: TaskBoardRepository,
) {
    // 받은 차례대로다. 끝난 것도 든다.
    fun read(ids: List<TaskId>): List<PriorTask> {
        if (ids.isEmpty()) return emptyList()
        val tasks: Map<TaskId, Task> = taskRepository.findAll(ids).associateBy { it.id }
        val pullRequests: Map<TaskId, PullRequest> = pullRequestRepository.findAll(ids).associateBy { it.taskId }
        return ids.mapNotNull { tasks[it] }.map { PriorTask(it, pullRequests[it.id]?.state) }
    }

    // 바로 앞의 작업이 아니라 이어진 것의 맨 앞들이다. 앞의 작업이 여럿이면 맨 앞도 여럿일 수 있다. 사람이 먼저 볼 것부터다. 다른 작업을 기다리지 않는 작업은 결과에 없다.
    fun findBlockers(tasks: List<Task>): Map<TaskId, List<PriorTask>> {
        val blocked: Set<TaskId> = taskBoardRepository.findBlocked(tasks.map { it.id })
        // 막힌 작업마다 아직 끝나지 않은 앞의 작업. 여기에 없는 것이 맨 앞이다. 앞으로 한 칸씩 옮겨 가며 채운다.
        val ahead: MutableMap<TaskId, List<TaskId>> = mutableMapOf()
        val found: MutableMap<TaskId, PriorTask> = mutableMapOf()
        var waiting: List<Task> = tasks.filter { it.id in blocked }
        while (waiting.isNotEmpty()) {
            val next: List<PriorTask> = read(waiting.flatMap { it.after }.distinct().filter { it !in found })
            next.forEach { found[it.task.id] = it }
            waiting.forEach { task -> ahead[task.id] = task.after.filter { found[it]?.isDone == false } }
            // 이미 본 것은 다시 보지 않는다.
            val again: Set<TaskId> = taskBoardRepository.findBlocked(next.map { it.task.id })
            waiting = next.map { it.task }.filter { it.id in again && it.id !in ahead }
        }
        return blocked.associateWith { id -> findFronts(id, ahead).map { found.getValue(it) }.sortedWith(URGENT_FIRST) }
    }

    private fun findFronts(id: TaskId, ahead: Map<TaskId, List<TaskId>>): List<TaskId> {
        val seen: MutableSet<TaskId> = mutableSetOf()
        var next: List<TaskId> = ahead.getValue(id)
        while (next.isNotEmpty()) next = next.filter { seen.add(it) }.flatMap { ahead[it].orEmpty() }
        return seen.filter { it !in ahead }
    }

    companion object {
        // 멈춘 것이 있으면 다른 것이 끝나도 시작하지 못한다. 그다음은 사람을 기다리는 것이다.
        private val URGENT_FIRST: Comparator<PriorTask> = compareBy(
            { prior ->
                when {
                    prior.isStopped -> 0
                    prior.task.status == TaskStatus.ASKED -> 1
                    prior.task.status == TaskStatus.FAILED || prior.task.status == TaskStatus.CANCELED -> 2
                    prior.task.status == TaskStatus.PR_OPENED -> 3
                    else -> 4
                }
            },
            { it.task.createdAt }, { it.task.id.value },
        )
    }
}

// 먼저 끝나야 할 작업과, 그 작업이 연 PR의 상태. 아직 열지 않았으면 없다.
class PriorTask(
    val task: Task,
    val pullRequestState: PullRequestState?,
) {
    // 뒤의 작업을 시작할 수 있다. TaskSql.PRIOR_ENDED와 같아야 한다.
    val isDone: Boolean
        get() = (task.status == TaskStatus.NO_CHANGES && !task.isUndecided) || pullRequestState == PullRequestState.MERGED

    // 그대로 두면 끝나지 않아 뒤의 작업도 시작하지 않는다. 바꿀 것이 없다는데 확인하지 못한 것도 사람이 정하거나 다시 맡겨야 한다. PR이 열려 있으면 고치다 실패했어도 병합할 수 있다.
    val isStopped: Boolean
        get() = pullRequestState == PullRequestState.CLOSED || (pullRequestState == null && (task.status == TaskStatus.FAILED || task.status == TaskStatus.CANCELED || task.isUndecided))
}
