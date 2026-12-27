package com.ade.domain

import com.ade.ConditionalOnAppMode
import com.ade.storage.ProjectRepository
import org.springframework.stereotype.Component
import org.springframework.transaction.support.TransactionTemplate

// 프로젝트를 보관하고, 확인하고 있던 새 설정도 그만두게 한다.
@Component
@ConditionalOnAppMode
class ProjectArchiver(
    private val projectRepository: ProjectRepository,
    private val projectMover: ProjectMover,
    private val verificationQueue: VerificationQueue,
    private val transactionTemplate: TransactionTemplate,
) {
    fun archive(viewer: Viewer, project: Project, expectedVersion: Int) = transactionTemplate.executeWithoutResult {
        // 다른 것을 읽기 전에 잠근다. 기다리는 사이에 접수한 작업과 확인까지 보인다.
        projectRepository.lock(project.id)
        projectMover.archive(project.id, expectedVersion, viewer.userId)
        verificationQueue.cancelAll(project.id, "프로젝트를 보관해 그만두었습니다.")
    }
}
