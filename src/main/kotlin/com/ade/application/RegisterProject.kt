package com.ade.application

import com.ade.ConditionalOnAppMode
import com.ade.domain.ProjectRegistrar
import com.ade.domain.ProjectRegistration
import com.ade.domain.UserToken
import com.ade.domain.Viewer
import org.springframework.stereotype.Service

// 기능: 저장소를 프로젝트로 등록. 이미 등록했으면 그 프로젝트를 돌려준다. 일은 아직 맡지 않는다.
@Service
@ConditionalOnAppMode
class RegisterProject(
    private val projectRegistrar: ProjectRegistrar,
) {
    fun execute(viewer: Viewer, token: UserToken, installationId: Long, gitHubRepositoryId: Long): ProjectRegistration =
        projectRegistrar.register(viewer, token, installationId, gitHubRepositoryId)
}
