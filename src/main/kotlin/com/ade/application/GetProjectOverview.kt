package com.ade.application

import com.ade.ConditionalOnAppMode
import com.ade.domain.ProjectAccess
import com.ade.domain.ProjectId
import com.ade.domain.ProjectOverview
import com.ade.domain.ProjectWorkReader
import com.ade.domain.Viewer
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional

// 기능: 프로젝트 하나의 상태와 맡긴 일, 지금 일을 맡길 수 있는지를 조회.
@Service
@ConditionalOnAppMode
class GetProjectOverview(
    private val projectAccess: ProjectAccess,
    private val projectWorkReader: ProjectWorkReader,
) {
    @Transactional(readOnly = true)
    fun execute(viewer: Viewer, projectId: ProjectId): ProjectOverview = projectWorkReader.readOverview(projectAccess.get(viewer, projectId))
}
