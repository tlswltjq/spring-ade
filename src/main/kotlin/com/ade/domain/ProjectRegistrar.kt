package com.ade.domain

import com.ade.ConditionalOnAppMode
import com.ade.storage.InstallationRepository
import com.ade.storage.ProjectAuditRepository
import com.ade.storage.ProjectRepository
import java.time.Clock
import java.time.Instant
import java.util.UUID
import org.springframework.stereotype.Component
import org.springframework.transaction.support.TransactionTemplate

// 저장소를 프로젝트로 등록한다. 초안만 만든다. 저장소의 명령은 사람이 확인을 맡긴 뒤에야 실행한다(VerificationQueue).
@Component
@ConditionalOnAppMode
class ProjectRegistrar(
    private val installationReader: InstallationReader,
    private val installationRepository: InstallationRepository,
    private val projectRepository: ProjectRepository,
    private val auditRepository: ProjectAuditRepository,
    private val projectMover: ProjectMover,
    private val projectBlocker: ProjectBlocker,
    private val clock: Clock,
    private val transactionTemplate: TransactionTemplate,
) {
    // 목록을 본 뒤에 권한이 바뀌었을 수 있어 등록하기 바로 전에 GitHub에 다시 묻는다.
    fun register(viewer: Viewer, token: UserToken, installationId: Long, gitHubRepositoryId: Long): ProjectRegistration {
        val found: UserRepository? = installationReader.readRepositories(viewer, token, installationId).find { it.repository.id == gitHubRepositoryId }
        if (found == null || !found.isAdmin || installationRepository.find(installationId)?.status != InstallationStatus.ACTIVE) throw RepositoryNotRegistrableException()
        val existing: Project? = projectRepository.findByRepository(gitHubRepositoryId)
        requireMine(viewer, existing)
        // 저장소를 새 설치의 것으로 적기 전에 막는다(InstallationSynchronizer.blockMoved). 다시 확인해야 풀린다.
        if (existing != null && existing.repository.installationId != installationId) projectBlocker.block(existing.id, InstallationSynchronizer.MOVED)
        return checkNotNull(transactionTemplate.execute { save(viewer, found.repository) })
    }

    // 저장소의 행을 먼저 적는다. 두 번 눌렀으면 둘째는 여기서 첫째가 끝나기를 기다렸다가, 첫째가 만든 프로젝트를 본다.
    private fun save(viewer: Viewer, repository: GitHubRepository): ProjectRegistration {
        val now: Instant = Instant.now(clock)
        installationRepository.save(repository, now)
        val id = ProjectId("prj_" + UUID.randomUUID().toString().replace("-", ""))
        val created: Boolean = projectRepository.append(
            Project(id, viewer.workspaceId, repository, ProjectState.DRAFT, activeRevisionId = null, watchFrom = null, version = 0, blockedReason = null, createdAt = now),
        )
        if (created) {
            auditRepository.append("REGISTER", "저장소 ${repository.id}(${repository.name})", now, viewer.userId, id)
            return ProjectRegistration(checkNotNull(projectRepository.find(id)), created = true)
        }
        val existing: Project = checkNotNull(projectRepository.findByRepository(repository.id))
        requireMine(viewer, existing)
        if (checkNotNull(projectRepository.lock(existing.id)).state == ProjectState.ARCHIVED) projectMover.restore(existing.id, viewer.userId)
        return ProjectRegistration(checkNotNull(projectRepository.find(existing.id)), created = false)
    }

    private fun requireMine(viewer: Viewer, project: Project?) {
        if (project != null && project.workspaceId != viewer.workspaceId) throw RepositoryTakenException()
    }
}
