package com.ade.application

import com.ade.ConditionalOnAppMode
import com.ade.domain.ProjectAccess
import com.ade.domain.ProjectNotFoundException
import com.ade.domain.TaskId
import com.ade.domain.TaskReader
import com.ade.domain.UnfinishedChange
import com.ade.domain.UnfinishedDesk
import com.ade.domain.Viewer
import org.springframework.stereotype.Service

// 기능: 작업에 남은 미완성 변경분의 보관 결과를 본다.
@Service
@ConditionalOnAppMode
class GetUnfinished(
    private val projectAccess: ProjectAccess,
    private val taskReader: TaskReader,
    private val unfinishedDesk: UnfinishedDesk,
) {
    fun execute(viewer: Viewer, taskId: TaskId): List<UnfinishedChange> {
        projectAccess.get(viewer, taskReader.readHistory(taskId).task.projectId ?: throw ProjectNotFoundException())
        return unfinishedDesk.findAll(taskId)
    }
}
