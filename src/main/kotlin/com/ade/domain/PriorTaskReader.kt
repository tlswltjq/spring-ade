package com.ade.domain

import com.ade.storage.PullRequestRepository
import com.ade.storage.TaskBoardRepository
import com.ade.storage.TaskRepository
import org.springframework.stereotype.Component

// 기다리는 작업을 막고 있는 작업을 찾는다. 앞의 작업도 다른 작업을 기다리면 그 앞을 따라간다.
@Component
class PriorTaskReader(
    private val taskRepository: TaskRepository,
    private val pullRequestRepository: PullRequestRepository,
    private val taskBoardRepository: TaskBoardRepository,
) {
    // 그 작업이 끝나기를 기다리는 작업의 수. 그 뒤로 이어진 것은 세지 않는다.
    fun countWaiting(id: TaskId): Int = taskRepository.findWaitingFor(listOf(id)).count { it.status == TaskStatus.QUEUED }

    // 바로 앞의 작업이 아니라 이어진 것의 맨 앞이다. 다른 작업을 기다리지 않는 작업은 결과에 없다.
    fun findBlockers(tasks: List<Task>): Map<TaskId, PriorTask> {
        val blocked: Set<TaskId> = taskBoardRepository.findBlocked(tasks.map { it.id })
        // 그 작업이 막고 있는 것들. 앞으로 한 칸씩 옮겨 간다. after는 접수할 때 이미 있던 작업이고, 나중에 바꿀 때는 TaskSequencer가 확인해 돌고 돌지 않는다.
        var waiting: Map<TaskId, List<TaskId>> = tasks.filter { it.id in blocked }.groupBy({ checkNotNull(it.after) }, { it.id })
        val found: MutableMap<TaskId, PriorTask> = mutableMapOf()
        while (waiting.isNotEmpty()) {
            val ids: List<TaskId> = waiting.keys.toList()
            val pullRequests: Map<TaskId, PullRequest> = pullRequestRepository.findAll(ids).associateBy { it.taskId }
            val blockedAgain: Set<TaskId> = taskBoardRepository.findBlocked(ids)
            val (middle: List<Task>, front: List<Task>) = taskRepository.findAll(ids).partition { it.id in blockedAgain }
            front.forEach { prior -> waiting.getValue(prior.id).forEach { found[it] = PriorTask(prior, pullRequests[prior.id]?.state) } }
            waiting = middle.groupBy({ checkNotNull(it.after) }, { waiting.getValue(it.id) }).mapValues { (_, ids) -> ids.flatten() }
        }
        return found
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
