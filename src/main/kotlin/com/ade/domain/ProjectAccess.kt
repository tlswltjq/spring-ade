package com.ade.domain

import com.ade.storage.ProjectRepository
import org.springframework.stereotype.Component

// 보는 사람이 볼 수 있는 프로젝트만 준다. 화면과 API의 모든 조회와 변경이 먼저 거친다. 없는 것과 남의 것을 구분하지 않고 ProjectNotFoundException이다.
@Component
class ProjectAccess(
    private val projectRepository: ProjectRepository,
) {
    fun findAll(viewer: Viewer): List<Project> = projectRepository.findAll(viewer.workspaceId)

    fun get(viewer: Viewer, id: ProjectId): Project = projectRepository.find(id)?.takeIf { it.workspaceId == viewer.workspaceId } ?: throw ProjectNotFoundException()
}
