package com.ade.application

import com.ade.ConditionalOnAppMode
import com.ade.domain.GoalId
import com.ade.domain.GoalReader
import com.ade.domain.GoalView
import com.ade.domain.ProjectAccess
import com.ade.domain.ProjectId
import com.ade.domain.Viewer
import org.springframework.stereotype.Service

// 기능: Goal 하나와 나눈 이슈, 작업, 쓴 비용을 읽는다.
@Service
@ConditionalOnAppMode
class GetGoal(
    private val projectAccess: ProjectAccess,
    private val goalReader: GoalReader,
) {
    fun execute(viewer: Viewer, projectId: ProjectId, id: GoalId): GoalView = goalReader.read(projectAccess.get(viewer, projectId), id)
}
