package com.ade.application

import com.ade.ConditionalOnAppMode
import com.ade.domain.ProjectId
import com.ade.domain.Viewer
import org.springframework.stereotype.Service

// 기능: 멈춘 프로젝트가 다시 일을 맡게 한다.
@Service
@ConditionalOnAppMode
class ResumeProject {
    fun execute(viewer: Viewer, projectId: ProjectId, expectedVersion: Int): Unit = TODO()
}
