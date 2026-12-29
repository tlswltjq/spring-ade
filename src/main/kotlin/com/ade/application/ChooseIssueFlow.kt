package com.ade.application

import com.ade.ConditionalOnAppMode
import com.ade.domain.IssueFlowMode
import com.ade.domain.IssueFlowPolicy
import com.ade.domain.IssueFlowWriter
import com.ade.domain.ProjectAccess
import com.ade.domain.ProjectId
import com.ade.domain.Viewer
import org.springframework.stereotype.Service

// 기능: 프로젝트의 이슈를 어디까지 자동으로 처리할지 저장.
@Service
@ConditionalOnAppMode
class ChooseIssueFlow(
    private val projectAccess: ProjectAccess,
    private val issueFlowWriter: IssueFlowWriter,
) {
    fun execute(viewer: Viewer, projectId: ProjectId, mode: IssueFlowMode): IssueFlowPolicy = issueFlowWriter.choose(viewer, projectAccess.get(viewer, projectId), mode)
}
