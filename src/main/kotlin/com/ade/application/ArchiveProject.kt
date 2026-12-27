package com.ade.application

import com.ade.ConditionalOnAppMode
import com.ade.domain.ProjectAccess
import com.ade.domain.ProjectArchiver
import com.ade.domain.ProjectId
import com.ade.domain.Viewer
import org.springframework.stereotype.Service

// 기능: 프로젝트를 보관한다. 기록은 남는다.
@Service
@ConditionalOnAppMode
class ArchiveProject(
    private val projectAccess: ProjectAccess,
    private val projectArchiver: ProjectArchiver,
) {
    fun execute(viewer: Viewer, projectId: ProjectId, expectedVersion: Int) =
        projectArchiver.archive(viewer, projectAccess.get(viewer, projectId), expectedVersion)
}
