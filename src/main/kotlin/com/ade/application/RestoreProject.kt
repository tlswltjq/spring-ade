package com.ade.application

import com.ade.ConditionalOnAppMode
import com.ade.domain.ProjectAccess
import com.ade.domain.ProjectId
import com.ade.domain.ProjectMover
import com.ade.domain.Viewer
import org.springframework.stereotype.Service

// 기능: 보관한 프로젝트를 되살린다. 다시 확인하고 활성화해야 일을 맡는다.
@Service
@ConditionalOnAppMode
class RestoreProject(
    private val projectAccess: ProjectAccess,
    private val projectMover: ProjectMover,
) {
    fun execute(viewer: Viewer, projectId: ProjectId) =
        projectMover.restore(projectAccess.get(viewer, projectId).id, viewer.userId)
}
