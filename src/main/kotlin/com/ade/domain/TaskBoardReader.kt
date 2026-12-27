package com.ade.domain

import com.ade.storage.ProjectRepository
import com.ade.storage.PullRequestRepository
import com.ade.storage.TaskBoardRepository
import com.ade.storage.TaskRepository
import org.springframework.beans.factory.ObjectProvider
import org.springframework.stereotype.Component

// 여러 저장소의 작업을 한눈에 볼 수 있게 세고, 조건에 맞는 작업을 읽는다.
@Component
class TaskBoardReader(
    private val projectCatalog: ProjectCatalog,
    private val projectRepository: ProjectRepository,
    private val taskBoardRepository: TaskBoardRepository,
    private val taskRepository: TaskRepository,
    private val pullRequestRepository: PullRequestRepository,
    private val priorTaskReader: PriorTaskReader,
    // worker를 끈 서버에는 없다.
    private val diskGuard: ObjectProvider<DiskGuard>,
) {
    // workspaceId가 없으면(ade.mode=local) 모두 읽는다.
    fun read(workspaceId: WorkspaceId?, filter: TaskFilter): TaskBoard {
        val counts: List<StageCount> = taskBoardRepository.count(workspaceId)
        val registered: List<String> = if (workspaceId == null) projectCatalog.findAll().map { it.name } else projectRepository.findAll(workspaceId).map { it.repository.name }
        val ids: List<TaskId> = taskBoardRepository.find(workspaceId, filter, TaskBoard.PAGE_SIZE)
        val tasks: Map<TaskId, Task> = taskRepository.findAll(ids).associateBy { it.id }
        val pullRequests: Map<TaskId, PullRequest> = pullRequestRepository.findAll(ids).associateBy { it.taskId }
        val blockers: Map<TaskId, PriorTask> = priorTaskReader.findBlockers(ids.map { tasks.getValue(it) })
        return TaskBoard(
            repos = (registered + counts.map { it.repo }).distinct().sorted(),
            counts = counts,
            tasks = ids.map { TaskSummary(tasks.getValue(it), pullRequests[it], blockers[it]) },
            diskShortage = diskGuard.ifAvailable?.findShortage(),
        )
    }
}
