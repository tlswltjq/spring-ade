package com.ade.application

import com.ade.ConditionalOnAppMode
import com.ade.domain.ProjectAccess
import com.ade.domain.ProjectId
import com.ade.domain.ProjectIssue
import com.ade.domain.ProjectWorkReader
import com.ade.domain.Viewer
import org.springframework.stereotype.Service

// 기능: 이슈 하나와 거기에 맡긴 일, 새로 맡길 때 고를 수 있는 것을 조회. GitHub를 부르므로 트랜잭션을 열지 않는다.
@Service
@ConditionalOnAppMode
class GetProjectIssue(
    private val projectAccess: ProjectAccess,
    private val projectWorkReader: ProjectWorkReader,
) {
    fun execute(viewer: Viewer, projectId: ProjectId, number: Int): ProjectIssue = projectWorkReader.readIssue(projectAccess.get(viewer, projectId), number)
}
