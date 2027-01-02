package com.ade.application

import com.ade.ConditionalOnAppMode
import com.ade.domain.AttemptId
import com.ade.domain.Project
import com.ade.domain.ProjectAccess
import com.ade.domain.ProjectNotFoundException
import com.ade.domain.TaskId
import com.ade.domain.TaskReader
import com.ade.domain.UnfinishedDesk
import com.ade.domain.UserToken
import com.ade.domain.Viewer
import org.springframework.stereotype.Service

// 기능: 보관한 미완성 변경분을 만료 전에 지운다.
@Service
@ConditionalOnAppMode
class DeleteUnfinished(
    private val projectAccess: ProjectAccess,
    private val taskReader: TaskReader,
    private val unfinishedDesk: UnfinishedDesk,
) {
    fun execute(viewer: Viewer, token: UserToken, taskId: TaskId, attemptId: AttemptId) {
        val project: Project = projectAccess.get(viewer, taskReader.readHistory(taskId).task.projectId ?: throw ProjectNotFoundException())
        unfinishedDesk.delete(viewer, token, project, taskId, attemptId)
    }
}
