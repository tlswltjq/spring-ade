package com.ade.application

import com.ade.ConditionalOnAppMode
import com.ade.domain.OngoingWork
import com.ade.domain.ProjectAccess
import com.ade.domain.ProjectWorkReader
import com.ade.domain.Viewer
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional

// 기능: 볼 수 있는 모든 프로젝트에서 보는 사람의 할 일과 그 밖의 끝나지 않은 작업, 프로젝트마다의 진행을 조회.
@Service
@ConditionalOnAppMode
class GetOngoingTasks(
    private val projectAccess: ProjectAccess,
    private val projectWorkReader: ProjectWorkReader,
) {
    @Transactional(readOnly = true)
    fun execute(viewer: Viewer): OngoingWork = projectWorkReader.readOngoing(viewer.workspaceId, projectAccess.findAll(viewer))
}
