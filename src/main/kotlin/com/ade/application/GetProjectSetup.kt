package com.ade.application

import com.ade.ConditionalOnAppMode
import com.ade.domain.ProjectId
import com.ade.domain.ProjectSetup
import com.ade.domain.Viewer
import org.springframework.stereotype.Service

// 기능: 프로젝트의 지금 설정과 마지막으로 확인한 결과를 조회.
@Service
@ConditionalOnAppMode
class GetProjectSetup {
    fun execute(viewer: Viewer, projectId: ProjectId): ProjectSetup = TODO()
}
