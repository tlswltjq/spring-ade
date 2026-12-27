package com.ade.domain

import com.ade.ConditionalOnAppMode
import com.ade.storage.InstallationRepository
import com.ade.storage.ProjectRepository
import com.ade.storage.VerificationRepository
import java.time.Instant
import org.springframework.beans.factory.ObjectProvider
import org.springframework.stereotype.Component
import org.springframework.transaction.support.TransactionTemplate

// 프로젝트가 일을 맡게 한다. 그때부터 쓴 댓글에만 움직이도록 GitHub의 시각을 먼저 읽는다. 이 컴퓨터의 시계는 어긋날 수 있다. 읽지 못하면 시작하지 않는다.
@Component
@ConditionalOnAppMode
class ProjectActivator(
    private val projectRepository: ProjectRepository,
    private val verificationRepository: VerificationRepository,
    private val installationRepository: InstallationRepository,
    // worker를 끈 서버에는 없다.
    private val issueComments: ObjectProvider<IssueComments>,
    private val projectMover: ProjectMover,
    private val transactionTemplate: TransactionTemplate,
) {
    // 마지막으로 저장한 설정의 마지막 확인이 성공했을 때만 활성화한다.
    fun activate(viewer: Viewer, project: Project, revisionId: RevisionId, expectedVersion: Int) {
        requireState(project, expectedVersion, setOf(ProjectState.DRAFT, ProjectState.READY, ProjectState.PAUSED))
        requireVerified(project.id, revisionId)
        val watchFrom: Instant = readGitHubTime(project)
        transactionTemplate.executeWithoutResult {
            projectRepository.lock(project.id)
            requireVerified(project.id, revisionId)
            projectMover.activate(project.id, revisionId, expectedVersion, watchFrom, viewer.userId)
        }
    }

    fun resume(viewer: Viewer, project: Project, expectedVersion: Int) {
        requireState(project, expectedVersion, setOf(ProjectState.PAUSED))
        projectMover.resume(project.id, expectedVersion, readGitHubTime(project), viewer.userId)
    }

    private fun requireState(project: Project, expectedVersion: Int, allowed: Set<ProjectState>) {
        if (project.version != expectedVersion) throw ProjectChangedException()
        if (project.state !in allowed) throw ProjectStateException(project.state)
    }

    private fun requireVerified(projectId: ProjectId, revisionId: RevisionId) {
        val isLatest: Boolean = projectRepository.findLatestRevision(projectId)?.id == revisionId
        if (!isLatest || verificationRepository.findLatest(revisionId)?.status != VerificationStatus.SUCCEEDED) throw RevisionNotVerifiedException()
    }

    // 저장소를 그 설치의 token으로 읽으므로 볼 수 있는지도 함께 확인된다.
    private fun readGitHubTime(project: Project): Instant {
        if (!installationRepository.isAccessible(project.repository.id, project.workspaceId)) throw RepositoryAccessLostException("설치가 멈췄거나 저장소를 볼 권한이 없습니다.")
        val comments: IssueComments = issueComments.ifAvailable ?: throw WorkerDisabledException()
        return try {
            comments.currentTime(project.ref)
        } catch (e: RepositoryAccessLostException) {
            throw e
        } catch (e: IllegalStateException) {
            // GitHub가 답은 했다. 권한이 없거나 저장소가 없다.
            throw RepositoryAccessLostException("GitHub가 저장소를 보여 주지 않습니다.").apply { initCause(e) }
        }
    }
}
