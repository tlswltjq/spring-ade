package com.ade.application

import com.ade.ConditionalOnAppMode
import com.ade.domain.ProjectAccess
import com.ade.domain.ProjectId
import com.ade.domain.UnfinishedDesk
import com.ade.domain.Viewer
import org.springframework.stereotype.Service

// 기능: 프로젝트가 미완성 변경분을 보관하는지 본다.
@Service
@ConditionalOnAppMode
class GetKeepUnfinished(
    private val projectAccess: ProjectAccess,
    private val unfinishedDesk: UnfinishedDesk,
) {
    fun execute(viewer: Viewer, projectId: ProjectId): Boolean = unfinishedDesk.isKept(projectAccess.get(viewer, projectId))
}
