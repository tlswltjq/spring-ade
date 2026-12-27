package com.ade.application

import com.ade.ConditionalOnAppMode
import com.ade.domain.ProjectAccess
import com.ade.domain.ProjectId
import com.ade.domain.ProjectTasks
import com.ade.domain.ProjectWorkReader
import com.ade.domain.Viewer
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional

// 기능: 프로젝트의 작업이 연 PR을 한 쪽씩 조회. page는 0부터 센다.
@Service
@ConditionalOnAppMode
class GetProjectPullRequests(
    private val projectAccess: ProjectAccess,
    private val projectWorkReader: ProjectWorkReader,
) {
    @Transactional(readOnly = true)
    fun execute(viewer: Viewer, projectId: ProjectId, page: Int): ProjectTasks = projectWorkReader.readPullRequests(projectAccess.get(viewer, projectId), page)
}
