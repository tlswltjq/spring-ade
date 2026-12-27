package com.ade.application

import com.ade.ConditionalOnAppMode
import com.ade.domain.AnalysisSubmission
import com.ade.domain.ProjectAccess
import com.ade.domain.ProjectId
import com.ade.domain.ProjectWorkSubmitter
import com.ade.domain.SubmissionKey
import com.ade.domain.Viewer
import org.springframework.stereotype.Service

// 기능: 프로젝트의 이슈를 분석으로 접수. 같은 key로 다시 요청하면 앞의 분석을 돌려준다.
@Service
@ConditionalOnAppMode
class SubmitProjectAnalysis(
    private val projectAccess: ProjectAccess,
    private val projectWorkSubmitter: ProjectWorkSubmitter,
) {
    fun execute(viewer: Viewer, projectId: ProjectId, key: SubmissionKey, issueNumber: Int, agent: String?): AnalysisSubmission =
        projectWorkSubmitter.submitAnalysis(projectAccess.get(viewer, projectId), key, issueNumber, agent)
}
