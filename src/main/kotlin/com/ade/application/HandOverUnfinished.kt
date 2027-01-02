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

// 기능: 구현 시간이 초과된 작업의 미완성 변경분을 patch로 인계받는다.
@Service
@ConditionalOnAppMode
class HandOverUnfinished(
    private val projectAccess: ProjectAccess,
    private val taskReader: TaskReader,
    private val unfinishedDesk: UnfinishedDesk,
) {
    fun execute(viewer: Viewer, token: UserToken, taskId: TaskId, attemptId: AttemptId): ByteArray {
        val project: Project = projectAccess.get(viewer, taskReader.readHistory(taskId).task.projectId ?: throw ProjectNotFoundException())
        return unfinishedDesk.download(viewer, token, project, taskId, attemptId)
    }
}
