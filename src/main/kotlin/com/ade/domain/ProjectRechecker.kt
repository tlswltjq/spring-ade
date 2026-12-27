package com.ade.domain

import com.ade.ConditionalOnAppMode
import com.ade.storage.InstallationRepository
import com.ade.storage.ProjectRepository
import java.time.Clock
import java.time.Instant
import org.springframework.stereotype.Component
import org.springframework.transaction.support.TransactionTemplate

// 프로젝트의 저장소를 아직 볼 수 있는지 GitHub에 다시 묻고, 상태를 거기에 맞춘다.
@Component
@ConditionalOnAppMode
class ProjectRechecker(
    private val gitHubApp: GitHubApp,
    private val installationRepository: InstallationRepository,
    private val projectRepository: ProjectRepository,
    private val projectMover: ProjectMover,
    private val clock: Clock,
    private val transactionTemplate: TransactionTemplate,
) {
    // 볼 수 있으면 막힌 것을 풀고, 아니면 막는다. 이미 막혔으면 그대로 둔다. GitHub에 닿지 않으면 아무것도 바꾸지 않고 GitHubUnavailableException이다.
    fun recheck(viewer: Viewer, project: Project): Project {
        if (project.state == ProjectState.ARCHIVED) throw ProjectStateException(project.state)
        val installationId: Long = project.repository.installationId
        val installation: GitHubInstallation? = gitHubApp.findInstallation(installationId)
        // 저장소를 옮기면 다른 설치의 것이 된다. 그 설치를 이 workspace에 연결하기 전에는 그 권한을 쓰지 않는다.
        val isLinked: Boolean = installationRepository.findAll(project.workspaceId).any { it.id == installationId }
        val repository: GitHubRepository? =
            if (installation?.status == InstallationStatus.ACTIVE && isLinked) gitHubApp.findRepositories(installationId).find { it.id == project.repository.id } else null
        transactionTemplate.executeWithoutResult {
            val now: Instant = Instant.now(clock)
            if (installation != null) installationRepository.save(installation, now) else installationRepository.markStatus(installationId, InstallationStatus.REMOVED, now)
            if (repository != null) {
                installationRepository.save(repository, now)
                if (projectRepository.lock(project.id)?.state == ProjectState.BLOCKED) projectMover.unblock(project.id, viewer.userId)
            } else {
                // 설치가 멈췄을 뿐이면 저장소의 목록은 알 수 없다.
                if (installation?.status == InstallationStatus.ACTIVE && isLinked) installationRepository.markInaccessible(project.repository.id, now)
                projectMover.block(project.id, if (isLinked) reasonOf(installation) else "저장소가 속한 GitHub App의 설치가 이 workspace에 연결되어 있지 않습니다.")
            }
        }
        return checkNotNull(projectRepository.find(project.id))
    }

    private fun reasonOf(installation: GitHubInstallation?): String = when (installation?.status) {
        null, InstallationStatus.REMOVED -> "GitHub App의 설치가 지워졌습니다."
        InstallationStatus.SUSPENDED -> "GitHub App의 설치가 멈춰 있습니다."
        InstallationStatus.ACTIVE -> "GitHub App이 이 저장소를 볼 수 없습니다. 설치의 저장소 목록을 확인해 주세요."
    }
}
