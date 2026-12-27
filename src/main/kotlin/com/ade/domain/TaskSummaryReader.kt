package com.ade.domain

import com.ade.storage.PullRequestRepository
import com.ade.storage.TaskRepository
import org.springframework.stereotype.Component

// 목록에 보여 줄 작업을 읽는다. 받은 차례대로 돌려준다.
@Component
class TaskSummaryReader(
    private val taskRepository: TaskRepository,
    private val pullRequestRepository: PullRequestRepository,
    private val priorTaskReader: PriorTaskReader,
    private val issueTitles: IssueTitles,
) {
    fun readAll(ids: List<TaskId>, autoMerges: Map<TaskId, AutoMergeState> = emptyMap()): List<TaskSummary> {
        val tasks: Map<TaskId, Task> = taskRepository.findAll(ids).associateBy { it.id }
        val pullRequests: Map<TaskId, PullRequest> = pullRequestRepository.findAll(ids).associateBy { it.taskId }
        val blockers: Map<TaskId, PriorTask> = priorTaskReader.findBlockers(ids.map { tasks.getValue(it) })
        val titles: Map<TaskId, String> = issueTitles.findAll(tasks.values)
        return ids.map { TaskSummary(tasks.getValue(it), pullRequests[it], blockers[it], autoMerges[it], titles[it]) }
    }
}
