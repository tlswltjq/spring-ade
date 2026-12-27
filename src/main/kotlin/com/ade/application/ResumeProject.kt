package com.ade.application

import com.ade.ConditionalOnAppMode
import com.ade.domain.ProjectAccess
import com.ade.domain.ProjectActivator
import com.ade.domain.ProjectId
import com.ade.domain.Viewer
import org.springframework.stereotype.Service

// 기능: 멈춘 프로젝트가 다시 일을 맡게 한다.
@Service
@ConditionalOnAppMode
class ResumeProject(
    private val projectAccess: ProjectAccess,
    private val projectActivator: ProjectActivator,
) {
    fun execute(viewer: Viewer, projectId: ProjectId, expectedVersion: Int) =
        projectActivator.resume(viewer, projectAccess.get(viewer, projectId), expectedVersion)
}
