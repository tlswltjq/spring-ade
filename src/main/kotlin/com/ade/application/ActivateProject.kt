package com.ade.application

import com.ade.ConditionalOnAppMode
import com.ade.domain.ProjectId
import com.ade.domain.RevisionId
import com.ade.domain.Viewer
import org.springframework.stereotype.Service

// 기능: 확인에 성공한 마지막 설정으로 일을 맡기 시작한다.
@Service
@ConditionalOnAppMode
class ActivateProject {
    fun execute(viewer: Viewer, projectId: ProjectId, revisionId: RevisionId, expectedVersion: Int): Unit = TODO()
}
