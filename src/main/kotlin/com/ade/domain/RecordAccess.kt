package com.ade.domain

import com.ade.storage.AnalysisRepository
import com.ade.storage.InquiryRepository
import com.ade.storage.ProjectRepository
import com.ade.storage.TaskRepository
import org.springframework.stereotype.Component

// 보는 사람이 그 작업과 분석, 질문을 보거나 바꿔도 되는지 확인한다. 화면과 API의 application이 가장 먼저 부른다. worker는 거치지 않고 모든 작업 공간의 것을 읽는다.
// ade.mode=local에는 로그인이 없어 viewer가 null이고 모두 된다. app에서 viewer가 없으면 모두 보여 주지 않고 LoginExpiredException이다.
@Component
class RecordAccess(
    private val mode: AdeMode,
    private val projectRepository: ProjectRepository,
    private val taskRepository: TaskRepository,
    private val analysisRepository: AnalysisRepository,
    private val inquiryRepository: InquiryRepository,
) {
    // 목록을 거를 작업 공간. local이면 null이다.
    fun scopeOf(viewer: Viewer?): WorkspaceId? = if (mode == AdeMode.LOCAL) null else (viewer ?: throw LoginExpiredException()).workspaceId

    // 없는 것과 남의 것을 구분하지 않는다. 둘 다 TaskNotFoundException, AnalysisNotFoundException, InquiryNotFoundException이다.
    fun requireVisible(viewer: Viewer?, id: TaskId) {
        findRepository(viewer, id)
    }

    fun requireVisible(viewer: Viewer?, id: AnalysisId) {
        findRepository(viewer, id)
    }

    fun requireVisible(viewer: Viewer?, id: InquiryId) {
        findRepository(viewer, id)
    }

    // 프로젝트로 옮기지 않은 기록은 볼 수만 있어 RecordNotMigratedException이다.
    fun requireChangeable(viewer: Viewer?, id: TaskId) = requireMigrated(findRepository(viewer, id))

    fun requireChangeable(viewer: Viewer?, id: AnalysisId) = requireMigrated(findRepository(viewer, id))

    fun requireChangeable(viewer: Viewer?, id: InquiryId) = requireMigrated(findRepository(viewer, id))

    // local이면 null이다.
    private fun findRepository(viewer: Viewer?, id: TaskId): RepositoryRef? {
        val workspaceId: WorkspaceId = scopeOf(viewer) ?: return null
        return taskRepository.find(id)?.repository?.takeIf { isVisible(workspaceId, it) } ?: throw TaskNotFoundException()
    }

    private fun findRepository(viewer: Viewer?, id: AnalysisId): RepositoryRef? {
        val workspaceId: WorkspaceId = scopeOf(viewer) ?: return null
        return analysisRepository.find(id)?.repository?.takeIf { isVisible(workspaceId, it) } ?: throw AnalysisNotFoundException()
    }

    private fun findRepository(viewer: Viewer?, id: InquiryId): RepositoryRef? {
        val workspaceId: WorkspaceId = scopeOf(viewer) ?: return null
        return inquiryRepository.find(id)?.repository?.takeIf { isVisible(workspaceId, it) } ?: throw InquiryNotFoundException()
    }

    // 목록을 거르는 조건(ProjectSql.visible)과 같아야 한다.
    private fun isVisible(workspaceId: WorkspaceId, repository: RepositoryRef): Boolean =
        repository.projectId == null || projectRepository.find(repository.projectId)?.workspaceId == workspaceId

    private fun requireMigrated(repository: RepositoryRef?) {
        if (repository != null && repository.projectId == null) throw RecordNotMigratedException()
    }
}

// 설정 파일로 쓰던 때의 기록이고 아직 프로젝트로 옮기지 않았다.
class RecordNotMigratedException : RuntimeException()
