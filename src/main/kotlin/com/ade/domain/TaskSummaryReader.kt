package com.ade.domain

import com.ade.storage.PullRequestRepository
import com.ade.storage.TaskRepository
import com.ade.storage.TurnRepository
import org.springframework.stereotype.Component

// 목록에 보여 줄 작업을 읽는다. 받은 차례대로 돌려준다.
@Component
class TaskSummaryReader(
    private val taskRepository: TaskRepository,
    private val pullRequestRepository: PullRequestRepository,
    private val priorTaskReader: PriorTaskReader,
    private val issueTitles: IssueTitles,
    private val turnRepository: TurnRepository,
    private val agentReader: AgentReader,
) {
    fun readAll(ids: List<TaskId>, autoMerges: Map<TaskId, AutoMergeState> = emptyMap()): List<TaskSummary> {
        val tasks: Map<TaskId, Task> = taskRepository.findAll(ids).associateBy { it.id }
        val pullRequests: Map<TaskId, PullRequest> = pullRequestRepository.findAll(ids).associateBy { it.taskId }
        val blockers: Map<TaskId, List<PriorTask>> = priorTaskReader.findBlockers(ids.map { tasks.getValue(it) })
        val titles: Map<TaskId, String> = issueTitles.findAll(tasks.values)
        val turns: Map<TaskId, TaskTurn> = turnRepository.findAll(ids)
        return ids.map { id ->
            val task: Task = tasks.getValue(id)
            val turn: TaskTurn = turns.getValue(id)
            TaskSummary(task, pullRequests[id], blockers[id].orEmpty(), autoMerges[id], titles[id], turn, if (turn.turn == Turn.AGENT) agentReader.findMissing(task) else null)
        }
    }

    fun readTurn(id: TaskId): TaskTurn = turnRepository.findAll(listOf(id)).getValue(id)
}
