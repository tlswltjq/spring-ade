package com.ade.application

import com.ade.ConditionalOnAppMode
import com.ade.domain.OngoingWork
import com.ade.domain.ProjectAccess
import com.ade.domain.ProjectWorkReader
import com.ade.domain.Viewer
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional

// 기능: 볼 수 있는 모든 프로젝트의 끝나지 않은 작업과 사람이 정할 분석을 조회.
@Service
@ConditionalOnAppMode
class GetOngoingTasks(
    private val projectAccess: ProjectAccess,
    private val projectWorkReader: ProjectWorkReader,
) {
    @Transactional(readOnly = true)
    fun execute(viewer: Viewer): OngoingWork = projectWorkReader.readOngoing(projectAccess.findAll(viewer))
}
