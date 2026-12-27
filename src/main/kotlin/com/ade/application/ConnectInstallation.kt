package com.ade.application

import com.ade.ConditionalOnAppMode
import com.ade.domain.InstallationReader
import com.ade.domain.UserToken
import com.ade.domain.Viewer
import org.springframework.stereotype.Service

// 기능: 로그인한 사람이 방금 설치한 GitHub App을 그 사람의 workspace에 연결한다.
@Service
@ConditionalOnAppMode
class ConnectInstallation(
    private val installationReader: InstallationReader,
) {
    fun execute(viewer: Viewer, token: UserToken, installationId: Long) = installationReader.connect(viewer, token, installationId)
}
