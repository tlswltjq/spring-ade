package com.ade.domain

import com.ade.storage.AutoMergeRepository
import org.springframework.stereotype.Component

// 자동 병합의 규칙과 진행을 읽는다.
@Component
class AutoMergeReader(
    private val autoMergeRepository: AutoMergeRepository,
) {
    fun readPolicy(project: Project): AutoMergePolicy = autoMergeRepository.findPolicy(project.id)

    fun find(task: Task): AutoMergeState? = task.projectId?.let { findAll(it, listOf(task.id)) }?.get(task.id)

    fun findAll(project: Project, ids: List<TaskId>): Map<TaskId, AutoMergeState> = findAll(project.id, ids)

    // 규칙을 끄면 더 움직이지 않으므로 이미 병합한 것만 있다.
    private fun findAll(id: ProjectId, ids: List<TaskId>): Map<TaskId, AutoMergeState> {
        val states: List<AutoMergeState> = autoMergeRepository.findAll(ids)
        if (states.isEmpty()) return emptyMap()
        val enabled: Boolean = autoMergeRepository.findPolicy(id).enabled
        return states.filter { enabled || it.status == AutoMergeStatus.MERGED }.associateBy { it.taskId }
    }
}
