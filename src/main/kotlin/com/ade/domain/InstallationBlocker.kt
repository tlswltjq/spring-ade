package com.ade.domain

import com.ade.ConditionalOnAppMode
import com.ade.storage.InstallationRepository
import com.ade.storage.ProjectRepository
import java.time.Clock
import java.time.Instant
import org.springframework.stereotype.Component

// 설치나 저장소를 쓸 수 없게 된 것을 적고 그 프로젝트를 막는다. 도중에 멈추면 다음에 맞출 때(InstallationSynchronizer) 다시 하도록, 프로젝트부터 막는다.
@Component
@ConditionalOnAppMode
class InstallationBlocker(
    private val projectRepository: ProjectRepository,
    private val installationRepository: InstallationRepository,
    private val accessLossHandler: AccessLossHandler,
    private val clock: Clock,
) {
    fun remove(installationId: Long) = lose(installationId, InstallationStatus.REMOVED, "GitHub App의 설치가 지워졌습니다.")

    fun suspend(installationId: Long) = lose(installationId, InstallationStatus.SUSPENDED, "GitHub App의 설치가 멈춰 있습니다.")

    // 그 설치에서 볼 수 없게 된 저장소. 그사이 다른 설치로 옮겨 간 것은 그대로 둔다.
    fun loseRepositories(installationId: Long, repositoryIds: Collection<Long>) = repositoryIds.forEach { id ->
        if (installationRepository.findRepository(id)?.installationId != installationId) return@forEach
        projectRepository.findByRepository(id)?.let { accessLossHandler.block(it.id, "GitHub App이 저장소를 볼 수 없게 되었습니다. 설치의 저장소 목록에서 빠졌거나, 저장소가 옮겨졌거나 지워졌습니다.") }
        installationRepository.markInaccessible(id, Instant.now(clock))
    }

    private fun lose(installationId: Long, status: InstallationStatus, reason: String) {
        projectRepository.findAll().filter { it.repository.installationId == installationId }.forEach { accessLossHandler.block(it.id, reason) }
        installationRepository.markStatus(installationId, status, Instant.now(clock))
    }
}
