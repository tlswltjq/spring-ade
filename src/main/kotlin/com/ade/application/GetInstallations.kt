package com.ade.application

import com.ade.ConditionalOnAppMode
import com.ade.domain.GitHubInstallation
import com.ade.domain.InstallationReader
import com.ade.domain.UserToken
import com.ade.domain.Viewer
import org.springframework.stereotype.Service

// 기능: 로그인한 사람이 볼 수 있는 App의 설치를 조회. workspace에 처음 연결하는 일도 한다.
@Service
@ConditionalOnAppMode
class GetInstallations(
    private val installationReader: InstallationReader,
) {
    fun execute(viewer: Viewer, token: UserToken): List<GitHubInstallation> = installationReader.readAll(viewer, token)
}
