package com.ade.domain

import com.ade.ConditionalOnAppMode
import com.ade.storage.InstallationRepository
import com.ade.storage.ProjectRepository
import org.springframework.stereotype.Component

// GitHub App으로 등록한 프로젝트의 token을 준다. 저장소마다 그 저장소만 쓸 수 있는 token이다.
@Component
@ConditionalOnAppMode
class AppCredentialProvider(
    private val projectRepository: ProjectRepository,
    private val installationRepository: InstallationRepository,
    private val tokens: InstallationTokens,
) : GitHubCredentialProvider {
    // 막힌 프로젝트에는 주지 않는다. 막힌 뒤에는 어디서 부르든 GitHub에 쓰지 못한다. 설정 파일의 token으로 대신하지 않는다.
    override fun access(repository: RepositoryRef): GitHubAccess = access(repository, checks = false)
    override fun checksAccess(repository: RepositoryRef): GitHubAccess = access(repository, checks = true)

    private fun access(repository: RepositoryRef, checks: Boolean): GitHubAccess {
        val projectId: ProjectId = repository.projectId ?: throw RepositoryAccessLostException("프로젝트로 등록하지 않은 저장소입니다.")
        val project: Project = projectRepository.find(projectId) ?: throw RepositoryAccessLostException("등록한 프로젝트가 없습니다.")
        if (project.state == ProjectState.BLOCKED) throw RepositoryAccessLostException(project.blockedReason ?: "프로젝트가 막혀 있습니다.")
        val found: GitHubRepository = project.repository
        // 다른 workspace가 연결한 설치의 권한을 빌려 쓰지 않는다.
        if (!installationRepository.isAccessible(found.id, project.workspaceId)) throw RepositoryAccessLostException("GitHub App으로 저장소를 볼 수 없습니다.")
        return GitHubAccess(found.name, tokens.get(found.installationId, found.id, checks))
    }

    // 다음에 access를 부르면 새로 받는다.
    override fun discard(repository: RepositoryRef, token: String): Boolean {
        tokens.discard(token)
        return true
    }
}
