package com.ade.application

import com.ade.ConditionalOnAppMode
import com.ade.domain.GoalDetail
import com.ade.domain.GoalId
import com.ade.domain.GoalReader
import com.ade.domain.GoalView
import com.ade.domain.ProjectAccess
import com.ade.domain.ProjectGate
import com.ade.domain.ProjectId
import com.ade.domain.Viewer
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional

// 기능: Goal 하나와, 그 작업과 Goal이 기다리는 이유를 조회. 이유가 필요 없으면 GetGoal을 쓴다.
@Service
@ConditionalOnAppMode
class GetGoalDetail(
    private val projectAccess: ProjectAccess,
    private val goalReader: GoalReader,
    private val projectGate: ProjectGate,
) {
    @Transactional(readOnly = true)
    fun execute(viewer: Viewer, projectId: ProjectId, id: GoalId): GoalDetail {
        val view: GoalView = goalReader.read(projectAccess.get(viewer, projectId), id)
        return GoalDetail(view, goalReader.readWaits(view), projectGate.findHold(view.project.ref))
    }
}
