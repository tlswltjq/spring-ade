package com.ade.application

import com.ade.ConditionalOnAppMode
import com.ade.domain.ProjectAccess
import com.ade.domain.ProjectId
import com.ade.domain.VerificationId
import com.ade.domain.VerificationQueue
import com.ade.domain.Viewer
import org.springframework.stereotype.Service

// 기능: 확인을 멈춘다. 이미 끝났으면 그대로 둔다.
@Service
@ConditionalOnAppMode
class CancelVerification(
    private val projectAccess: ProjectAccess,
    private val verificationQueue: VerificationQueue,
) {
    fun execute(viewer: Viewer, projectId: ProjectId, verificationId: VerificationId) =
        verificationQueue.cancel(projectAccess.get(viewer, projectId).id, verificationId)
}
