package com.ade.application

import com.ade.ConditionalOnAppMode
import com.ade.domain.GoalId
import com.ade.domain.GoalReader
import com.ade.domain.GoalStopper
import com.ade.domain.GoalView
import com.ade.domain.Project
import com.ade.domain.ProjectAccess
import com.ade.domain.ProjectId
import com.ade.domain.Viewer
import org.springframework.stereotype.Service

// 기능: Goal을 멈춘다. 기다리거나 실행 중인 작업도 취소한다. 이미 멈췄으면 그대로다.
@Service
@ConditionalOnAppMode
class StopGoal(
    private val projectAccess: ProjectAccess,
    private val goalReader: GoalReader,
    private val goalStopper: GoalStopper,
) {
    fun execute(viewer: Viewer, projectId: ProjectId, id: GoalId): GoalView {
        val project: Project = projectAccess.get(viewer, projectId)
        goalStopper.stop(goalReader.find(project, id).id)
        return goalReader.read(project, id)
    }
}
