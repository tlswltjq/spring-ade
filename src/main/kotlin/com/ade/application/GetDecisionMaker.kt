package com.ade.application

import com.ade.ConditionalOnAppMode
import com.ade.domain.DecisionMakers
import com.ade.domain.Project
import com.ade.domain.ProjectAccess
import com.ade.domain.ProjectId
import com.ade.domain.Viewer
import org.springframework.stereotype.Service

// 기능: 따로 정하지 않았을 때 최종 결정권자가 될 사람을 조회.
@Service
@ConditionalOnAppMode
class GetDecisionMaker(
    private val projectAccess: ProjectAccess,
    private val decisionMakers: DecisionMakers,
) {
    fun execute(viewer: Viewer, projectId: ProjectId): String {
        val project: Project = projectAccess.get(viewer, projectId)
        return decisionMakers.findDefault(project.id, project.ref)
    }
}
