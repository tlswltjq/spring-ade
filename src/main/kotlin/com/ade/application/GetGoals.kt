package com.ade.application

import com.ade.ConditionalOnAppMode
import com.ade.domain.GoalReader
import com.ade.domain.GoalView
import com.ade.domain.ProjectAccess
import com.ade.domain.ProjectId
import com.ade.domain.Viewer
import org.springframework.stereotype.Service

// 기능: 프로젝트의 Goal을 새 것부터 읽는다.
@Service
@ConditionalOnAppMode
class GetGoals(
    private val projectAccess: ProjectAccess,
    private val goalReader: GoalReader,
) {
    fun execute(viewer: Viewer, projectId: ProjectId): List<GoalView> = goalReader.readAll(projectAccess.get(viewer, projectId))
}
