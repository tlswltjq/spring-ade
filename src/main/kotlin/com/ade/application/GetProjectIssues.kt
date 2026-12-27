package com.ade.application

import com.ade.ConditionalOnAppMode
import com.ade.domain.ProjectAccess
import com.ade.domain.ProjectId
import com.ade.domain.ProjectIssues
import com.ade.domain.ProjectWorkReader
import com.ade.domain.Viewer
import org.springframework.stereotype.Service

// 기능: GitHub의 열린 이슈와 거기에 맡긴 일을 한 쪽씩 조회. page는 0부터 센다. GitHub를 부르므로 트랜잭션을 열지 않는다.
@Service
@ConditionalOnAppMode
class GetProjectIssues(
    private val projectAccess: ProjectAccess,
    private val projectWorkReader: ProjectWorkReader,
) {
    fun execute(viewer: Viewer, projectId: ProjectId, page: Int): ProjectIssues = projectWorkReader.readIssues(projectAccess.get(viewer, projectId), page)
}
