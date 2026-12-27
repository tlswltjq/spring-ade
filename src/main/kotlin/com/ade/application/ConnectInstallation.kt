package com.ade.application

import com.ade.ConditionalOnAppMode
import com.ade.domain.InstallationNotConfirmedException
import com.ade.domain.InstallationReader
import com.ade.domain.UserToken
import com.ade.domain.Viewer
import org.springframework.stereotype.Service

// 기능: 로그인한 사람이 방금 설치한 GitHub App을 그 사람의 workspace에 연결한다. 설치의 id는 주소로 받아 누구나 바꿀 수 있으므로, 그 사람의 token으로 GitHub에 다시 묻는다.
@Service
@ConditionalOnAppMode
class ConnectInstallation(
    private val installationReader: InstallationReader,
) {
    fun execute(viewer: Viewer, token: UserToken, installationId: Long) {
        if (installationReader.readAll(viewer, token).none { it.id == installationId }) throw InstallationNotConfirmedException()
    }
}
