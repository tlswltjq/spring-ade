package com.ade.application

import com.ade.ConditionalOnAppMode
import com.ade.domain.ProjectAccess
import com.ade.domain.ProjectId
import com.ade.domain.ProjectSetupReader
import com.ade.domain.ProjectVerification
import com.ade.domain.VerificationId
import com.ade.domain.Viewer
import org.springframework.stereotype.Service

// 기능: 확인이 어떻게 됐는지 조회.
@Service
@ConditionalOnAppMode
class GetVerification(
    private val projectAccess: ProjectAccess,
    private val projectSetupReader: ProjectSetupReader,
) {
    fun execute(viewer: Viewer, projectId: ProjectId, verificationId: VerificationId): ProjectVerification =
        projectSetupReader.readVerification(projectAccess.get(viewer, projectId), verificationId)
}
