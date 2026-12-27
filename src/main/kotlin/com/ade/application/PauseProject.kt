package com.ade.application

import com.ade.ConditionalOnAppMode
import com.ade.domain.ProjectAccess
import com.ade.domain.ProjectId
import com.ade.domain.ProjectMover
import com.ade.domain.Viewer
import org.springframework.stereotype.Service

// 기능: 새 일을 시작하지 않게 멈춘다. 실행 중인 작업은 끝까지 한다.
@Service
@ConditionalOnAppMode
class PauseProject(
    private val projectAccess: ProjectAccess,
    private val projectMover: ProjectMover,
) {
    fun execute(viewer: Viewer, projectId: ProjectId, expectedVersion: Int) =
        projectMover.pause(projectAccess.get(viewer, projectId).id, expectedVersion, viewer.userId)
}
