package com.ade.domain

import com.ade.ConditionalOnAppMode
import com.ade.storage.InstallationRepository
import com.ade.storage.ProjectAuditRepository
import com.ade.storage.ProjectRepository
import org.springframework.stereotype.Component
import org.springframework.transaction.support.TransactionTemplate

// 프로젝트의 저장소를 아직 볼 수 있는지 GitHub에 다시 묻고, 상태를 거기에 맞춘다. 설치 전체를 맞추므로 같은 설치의 다른 프로젝트도 함께 막힌다.
@Component
@ConditionalOnAppMode
class ProjectRechecker(
    private val installationSynchronizer: InstallationSynchronizer,
    private val installationRepository: InstallationRepository,
    private val projectRepository: ProjectRepository,
    private val auditRepository: ProjectAuditRepository,
    private val projectMover: ProjectMover,
    private val projectBlocker: ProjectBlocker,
    private val transactionTemplate: TransactionTemplate,
) {
    // 볼 수 있으면 막힌 것을 풀고, 아니면 막는다. 이미 막혔으면 그대로 둔다. GitHub에 닿지 않으면 아무것도 바꾸지 않고 GitHubUnavailableException이다.
    // 무엇이 바뀌었는지는 돌려준 것으로 RecheckReader가 읽는다.
    fun recheck(viewer: Viewer, project: Project): RecheckId {
        if (project.state == ProjectState.ARCHIVED) throw ProjectStateException(project.state)
        val installationId: Long = project.repository.installationId
        val before: Long = auditRepository.findLastId()
        installationSynchronizer.synchronize(installationId)
        val accessible: Boolean = checkNotNull(
            transactionTemplate.execute {
                val state: ProjectState? = projectRepository.lock(project.id)?.state
                installationRepository.isAccessible(project.repository.id, project.workspaceId).also { if (it && state == ProjectState.BLOCKED) projectMover.unblock(project.id, viewer.userId) }
            },
        )
        // 권한을 잃은 것은 위에서 이미 막았다. 여기서 막는 것은 저장소를 옮겨 간 계정의 설치를 아직 연결하지 않은 때다. 연결하기 전에는 그 권한을 쓰지 않는다.
        if (!accessible) projectBlocker.block(project.id, "저장소가 속한 GitHub App의 설치가 이 workspace에 연결되어 있지 않습니다.")
        return RecheckId(installationId, before, auditRepository.findLastId())
    }
}
