package com.ade.application

import com.ade.ConditionalOnAppMode
import com.ade.domain.IssueFlow
import com.ade.domain.IssueFlowReader
import com.ade.domain.ProjectAccess
import com.ade.domain.ProjectId
import com.ade.domain.Viewer
import org.springframework.stereotype.Service

// 기능: 프로젝트의 이슈 자동 처리 설정과 최근에 분류한 이슈를 조회.
@Service
@ConditionalOnAppMode
class GetIssueFlow(
    private val projectAccess: ProjectAccess,
    private val issueFlowReader: IssueFlowReader,
) {
    fun execute(viewer: Viewer, projectId: ProjectId): IssueFlow = issueFlowReader.read(projectAccess.get(viewer, projectId))
}
