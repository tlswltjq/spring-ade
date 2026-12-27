package com.ade.application

import com.ade.ConditionalOnAppMode
import com.ade.domain.ProjectId
import com.ade.domain.ProjectVerification
import com.ade.domain.RevisionId
import com.ade.domain.Viewer
import org.springframework.stereotype.Service

// 기능: 저장한 설정의 검증이 도는지 확인하기를 맡긴다. 결과는 GetVerification으로 본다.
@Service
@ConditionalOnAppMode
class StartVerification {
    fun execute(viewer: Viewer, projectId: ProjectId, revisionId: RevisionId): ProjectVerification = TODO()
}
