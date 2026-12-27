package com.ade.domain

import com.ade.ConditionalOnAppMode
import com.ade.storage.InstallationRepository
import com.ade.storage.ProjectAuditRepository
import com.ade.storage.ProjectRepository
import java.time.Clock
import java.time.Instant
import org.springframework.stereotype.Component
import org.springframework.transaction.support.TransactionTemplate

// 로그인한 사람이 GitHub에서 볼 수 있는 설치와 저장소를 읽는다. 늘 그 사람의 token으로 GitHub에 묻는다. DB에 적어 둔 것이나 요청에 적힌 id만 믿지 않는다.
@Component
@ConditionalOnAppMode
class InstallationReader(
    private val userGitHub: UserGitHub,
    private val installationRepository: InstallationRepository,
    private val projectRepository: ProjectRepository,
    private val auditRepository: ProjectAuditRepository,
    private val clock: Clock,
    private val transactionTemplate: TransactionTemplate,
) {
    // 그 사람의 workspace에 연결된 설치. 아직 어디에도 연결되지 않은 것은 연결한다. 다른 workspace의 것은 옮기지 않고 뺀다.
    fun readAll(viewer: Viewer, token: UserToken): List<GitHubInstallation> {
        val visible: List<GitHubInstallation> = userGitHub.findInstallations(token)
        // 동시에 불러도 서로를 기다리지 않게 늘 id 순서로 적는다.
        return visible.sortedBy { it.id }
            .filter { link(viewer, it) }
            .sortedBy { it.accountLogin.lowercase() }
    }

    // 방금 설치한 것 하나를 연결한다. id는 주소로 받아 누구나 바꿀 수 있다. 그 사람이 볼 수 없거나 다른 workspace의 것이면 아무것도 적지 않는다.
    fun connect(viewer: Viewer, token: UserToken, installationId: Long) {
        val installation: GitHubInstallation = userGitHub.findInstallations(token).find { it.id == installationId } ?: throw InstallationNotConfirmedException()
        if (!link(viewer, installation)) throw InstallationNotConfirmedException()
    }

    // 다른 workspace의 것이면 false이고, 적은 것을 되돌린다.
    private fun link(viewer: Viewer, installation: GitHubInstallation): Boolean = checkNotNull(
        transactionTemplate.execute { status ->
            val now: Instant = Instant.now(clock)
            val isLinked: Boolean = isLinked(viewer, installation.id)
            installationRepository.save(installation, now)
            val isAssigned: Boolean = installationRepository.assign(installation.id, viewer.workspaceId)
            if (!isAssigned) status.setRollbackOnly()
            if (isAssigned && !isLinked) auditRepository.append("CONNECT_INSTALLATION", "${installation.accountLogin} (설치 ${installation.id})", now, viewer.userId)
            isAssigned
        },
    )

    // 이름에 query가 든 저장소를 한 쪽씩. 이름 순서다.
    fun readCandidates(viewer: Viewer, token: UserToken, installationId: Long, query: String?, page: Int): RepositoryCandidates {
        val number: Int = maxOf(page, 1)
        val text: String = query.orEmpty().trim()
        val pages: List<List<UserRepository>> = readRepositories(viewer, token, installationId)
            .filter { it.repository.name.contains(text, ignoreCase = true) }
            .sortedBy { it.repository.name.lowercase() }
            .chunked(PAGE_SIZE)
        return RepositoryCandidates(pages.getOrNull(number - 1).orEmpty().map { toCandidate(viewer, it) }, number, hasNext = number < pages.size)
    }

    private fun toCandidate(viewer: Viewer, found: UserRepository): RepositoryCandidate {
        val project: Project? = projectRepository.findByRepository(found.repository.id)
        return RepositoryCandidate(found.repository, found.isAdmin, project?.takeIf { it.workspaceId == viewer.workspaceId }?.id, isTaken = project != null)
    }

    // 그 설치에서 그 사람이 볼 수 있는 저장소 모두. 연결하지 않았거나 볼 수 없는 설치면 InstallationNotFoundException이다.
    fun readRepositories(viewer: Viewer, token: UserToken, installationId: Long): List<UserRepository> {
        if (!isLinked(viewer, installationId)) throw InstallationNotFoundException()
        return userGitHub.findRepositories(token, installationId) ?: throw InstallationNotFoundException()
    }

    private fun isLinked(viewer: Viewer, installationId: Long): Boolean = installationRepository.findAll(viewer.workspaceId).any { it.id == installationId }

    companion object {
        private const val PAGE_SIZE = 30
    }
}
