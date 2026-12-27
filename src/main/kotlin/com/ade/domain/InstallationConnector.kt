package com.ade.domain

import com.ade.ConditionalOnAppMode
import com.ade.storage.InstallationRepository
import com.ade.storage.ProjectAuditRepository
import java.time.Clock
import java.time.Instant
import org.springframework.stereotype.Component
import org.springframework.transaction.support.TransactionTemplate

// GitHub App의 설치를 workspace에 연결한다. 설치의 id는 주소로 받아 누구나 바꿀 수 있으므로, 그 사람의 token으로 GitHub에 다시 묻는다.
@Component
@ConditionalOnAppMode
class InstallationConnector(
    private val userGitHub: UserGitHub,
    private val installationRepository: InstallationRepository,
    private val projectAuditRepository: ProjectAuditRepository,
    private val transactionTemplate: TransactionTemplate,
    private val clock: Clock,
) {
    fun connect(viewer: Viewer, token: UserToken, installationId: Long) {
        val installation: GitHubInstallation = userGitHub.findInstallations(token).find { it.id == installationId } ?: throw InstallationNotConfirmedException()
        val now: Instant = Instant.now(clock)
        transactionTemplate.executeWithoutResult {
            installationRepository.save(installation, now)
            // 다른 workspace의 것이면 옮기지 않고, 위에서 적은 것도 되돌린다.
            if (!installationRepository.assign(installationId, viewer.workspaceId)) throw InstallationNotConfirmedException()
            projectAuditRepository.append("CONNECT_INSTALLATION", "${installation.accountLogin} (설치 $installationId)", now, viewer.userId)
        }
    }
}
