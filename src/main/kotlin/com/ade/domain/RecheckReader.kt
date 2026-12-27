package com.ade.domain

import com.ade.ConditionalOnAppMode
import com.ade.storage.InstallationRepository
import com.ade.storage.ProjectAuditRepository
import com.ade.storage.ProjectRepository
import org.springframework.stereotype.Component

// 권한을 다시 확인하면 어디까지 미치는지와, 확인해서 무엇이 바뀌었는지를 읽는다. 볼 수 있는 프로젝트인지는 부르는 쪽이 ProjectAccess로 먼저 확인한다.
// 다른 workspace의 프로젝트도 함께 막힐 수 있지만, 그것이 있다는 것도 알리지 않는다.
@Component
@ConditionalOnAppMode
class RecheckReader(
    private val installationRepository: InstallationRepository,
    private val projectRepository: ProjectRepository,
    private val auditRepository: ProjectAuditRepository,
) {
    fun readScope(project: Project): RecheckScope {
        val installationId: Long = project.repository.installationId
        return RecheckScope(checkNotNull(installationRepository.find(installationId)).accountLogin, findOthers(project, installationId))
    }

    fun readResult(project: Project, id: RecheckId): RecheckResult {
        val moves: Map<ProjectId, BlockAudit> = auditRepository.findLastBlocks(id, project.id).associateBy { it.projectId }
        val others: List<Project> = findOthers(project, id.installationId)
        return RecheckResult(
            project,
            unblocked = moves[project.id]?.isBlocked == false,
            blocked = others.filter { it.state == ProjectState.BLOCKED }.mapNotNull { other -> moves[other.id]?.takeIf { it.isBlocked }?.let { BlockedProject(other, it.reason) } },
            reachable = others.filter { it.state == ProjectState.BLOCKED && moves[it.id]?.isBlocked != true && installationRepository.isAccessible(it.repository.id, it.workspaceId) },
        )
    }

    private fun findOthers(project: Project, installationId: Long): List<Project> =
        projectRepository.findAll(project.workspaceId).filter { it.id != project.id && it.repository.installationId == installationId && it.state != ProjectState.ARCHIVED }.sortedBy { it.repository.name }
}

// 프로젝트 하나를 막거나 푼 기록.
class BlockAudit(
    val projectId: ProjectId,
    val isBlocked: Boolean,
    val reason: String,
)
