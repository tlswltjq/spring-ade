package com.ade.domain

import com.ade.storage.AutoMergeRepository
import com.ade.storage.PullRequestRepository
import com.ade.storage.RestorationRepository
import com.ade.storage.TaskFixRepository
import com.ade.storage.TaskRepository
import org.springframework.stereotype.Component

// 자동 병합의 규칙과 진행을 읽는다.
@Component
class AutoMergeReader(
    private val autoMergeRepository: AutoMergeRepository,
    private val taskRepository: TaskRepository,
    private val pullRequestRepository: PullRequestRepository,
    private val taskFixRepository: TaskFixRepository,
    private val restorationRepository: RestorationRepository,
) {
    fun readPolicy(project: Project): AutoMergePolicy = autoMergeRepository.findPolicy(project.id)

    // Goal을 시작하면 자동 병합을 켤지(AutoMergeWriter.turnOnForGoals). policy는 그 프로젝트의 지금 규칙이다. 사람이 정한 적이 없을 때만 켠다.
    // 백업에서 되살린 뒤에는 그전에 있던 프로젝트를 켜지 않는다. 백업한 뒤에 사람이 껐는데 그 기록이 없을 수 있다.
    fun turnsOnForGoals(project: Project, policy: AutoMergePolicy): Boolean = policy.version == 0 && restorationRepository.findLast()?.isAfter(project.createdAt) != true

    // 끈 뒤에도 전에 한 일을 볼 수 있다.
    fun readResults(project: Project): AutoMergeResults {
        val held: List<AutoMergeState> = autoMergeRepository.findHeld(project.id, MAX_RECORDS)
        val merged: List<AutoMergeState> = autoMergeRepository.findMerged(project.id, MAX_RECORDS)
        val ids: List<TaskId> = (held + merged).map { it.taskId }
        val tasks: Map<TaskId, Task> = taskRepository.findAll(ids).associateBy { it.id }
        val pullRequests: Map<TaskId, PullRequest> = pullRequestRepository.findAll(ids).associateBy { it.taskId }
        fun toRecord(state: AutoMergeState): AutoMergeRecord {
            val review: TaskFix? = taskFixRepository.findAll(state.taskId).lastOrNull { it.cause is FixCause.MergeReview && it.cause.isAgainst(tasks.getValue(state.taskId)) && (it.headCommit == state.headCommit || it.headCommit in state.earlierHeads) && it.report != null }
            return AutoMergeRecord(tasks.getValue(state.taskId), pullRequests.getValue(state.taskId), state, review?.report)
        }
        return AutoMergeResults(autoMergeRepository.count(project.id), held.map { toRecord(it) }, merged.map { toRecord(it) })
    }

    fun find(task: Task): AutoMergeState? = task.projectId?.let { findAll(it, listOf(task.id)) }?.get(task.id)

    fun findAll(project: Project, ids: List<TaskId>): Map<TaskId, AutoMergeState> = findAll(project.id, ids)

    // 여러 프로젝트의 것.
    fun findAll(tasks: List<TaskId>): Map<TaskId, AutoMergeState> = taskRepository.findAll(tasks).filter { it.projectId != null }.groupBy { checkNotNull(it.projectId) }
        .map { (projectId, group) -> findAll(projectId, group.map { it.id }) }.fold(emptyMap()) { all, found -> all + found }

    // 규칙을 끄면 더 움직이지 않으므로 이미 병합한 것만 있다. 밖에서 연 PR은 따로 켜고 끈다(AutoMergePolicy.outside).
    private fun findAll(id: ProjectId, ids: List<TaskId>): Map<TaskId, AutoMergeState> {
        val states: List<AutoMergeState> = autoMergeRepository.findAll(ids)
        if (states.isEmpty()) return emptyMap()
        val policy: AutoMergePolicy = autoMergeRepository.findPolicy(id)
        val outside: Set<TaskId> = taskRepository.findAll(states.map { it.taskId }).filter { it.kind == TaskKind.REVIEW }.map { it.id }.toSet()
        return states.filter { it.status == AutoMergeStatus.MERGED || if (it.taskId in outside) policy.outside != OutsideReview.OFF else policy.enabled }.associateBy { it.taskId }
    }

    companion object {
        private const val MAX_RECORDS = 30
    }
}
