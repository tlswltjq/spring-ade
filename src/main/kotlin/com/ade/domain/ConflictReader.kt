package com.ade.domain

import com.ade.storage.ConflictComparisonRepository
import com.ade.storage.PullRequestRepository
import com.ade.storage.TaskRepository
import org.springframework.stereotype.Component

// 충돌한 PR에서 무엇을 정할지 보여 줄 것을 DB에서만 읽는다. git이나 GitHub를 부르지 않는다.
@Component
class ConflictReader(
    private val conflictComparisonRepository: ConflictComparisonRepository,
    private val taskRepository: TaskRepository,
    private val pullRequestRepository: PullRequestRepository,
    private val taskFixReader: TaskFixReader,
    private val issueTitles: IssueTitles,
    private val projectGate: ProjectGate,
) {
    fun read(task: Task): ConflictDetail {
        val sameIssue: Map<TaskId, Task> = taskRepository.findAll(task.repository, task.issueNumber).filter { it.id != task.id }.associateBy { it.id }
        return ConflictDetail(
            task,
            issueTitles.findAll(listOf(task))[task.id],
            pullRequestRepository.find(task.id),
            conflictComparisonRepository.find(task.id),
            taskFixReader.findAll(task.id),
            pullRequestRepository.findAll(sameIssue.keys.toList()).filter { it.state == PullRequestState.MERGED }.sortedByDescending { it.endedAt }.map { MergedPullRequest(sameIssue.getValue(it.taskId), it) },
            taskRepository.findWaitingFor(listOf(task.id)).filter { it.status == TaskStatus.QUEUED },
            projectGate.findHold(task.repository),
        )
    }

    // 지금의 PR commit을 견준 것이 있는지. 작업 상세가 비교로 보내는 link를 그릴 때 쓴다.
    fun isCompared(pullRequest: PullRequest?): Boolean =
        pullRequest != null && pullRequest.conflicted && pullRequest.state == PullRequestState.OPEN && conflictComparisonRepository.isCompared(pullRequest.taskId)
}

class ConflictDetail(
    val task: Task,
    val title: String?,
    val pullRequest: PullRequest?,
    // 아직 견주지 않았으면 없다.
    val comparison: ConflictComparison?,
    val fixes: List<TaskFix>,
    // 같은 이슈로 ADE가 연 다른 PR 가운데 병합된 것. 나중에 병합된 것부터다.
    val merged: List<MergedPullRequest>,
    // 이 PR이 병합되기를 기다리는 작업.
    val waiting: List<Task>,
    val hold: ProjectHold?,
)

class MergedPullRequest(
    val task: Task,
    val pullRequest: PullRequest,
)
