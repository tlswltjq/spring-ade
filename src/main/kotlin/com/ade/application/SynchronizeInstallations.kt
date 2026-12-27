package com.ade.application

import com.ade.ConditionalOnAppMode
import com.ade.domain.InstallationSynchronizer
import org.springframework.stereotype.Service

// GitHub App의 설치와 저장소를 GitHub의 지금 상태에 맞춘다. 켤 때와 5분마다, 그리고 사람이 누를 때 부른다. 맞추지 못한 설치의 수를 돌려준다.
@Service
@ConditionalOnAppMode
class SynchronizeInstallations(
    private val installationSynchronizer: InstallationSynchronizer,
) {
    // GitHub에 닿지 않으면 GitHubUnavailableException이고 아무것도 바꾸지 않는다.
    fun execute(): Int = installationSynchronizer.synchronizeAll()
}
