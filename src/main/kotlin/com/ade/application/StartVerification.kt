package com.ade.application

import com.ade.ConditionalOnAppMode
import com.ade.domain.ProjectAccess
import com.ade.domain.ProjectId
import com.ade.domain.ProjectVerification
import com.ade.domain.RevisionId
import com.ade.domain.VerificationQueue
import com.ade.domain.Viewer
import org.springframework.stereotype.Service

// 기능: 저장한 설정의 검증이 도는지 확인하기를 맡긴다. activate면 통과한 뒤 바로 그 설정으로 일을 맡기 시작한다. 결과는 GetVerification으로 본다.
@Service
@ConditionalOnAppMode
class StartVerification(
    private val projectAccess: ProjectAccess,
    private val verificationQueue: VerificationQueue,
) {
    fun execute(viewer: Viewer, projectId: ProjectId, revisionId: RevisionId, activate: Boolean): ProjectVerification =
        verificationQueue.submit(projectAccess.get(viewer, projectId).id, revisionId, viewer.userId, activate)
}
