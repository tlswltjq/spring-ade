package com.ade.application

import com.ade.ConditionalOnAppMode
import com.ade.domain.GoalId
import com.ade.domain.GoalReader
import com.ade.domain.GoalReviser
import com.ade.domain.GoalView
import com.ade.domain.Project
import com.ade.domain.ProjectAccess
import com.ade.domain.ProjectId
import com.ade.domain.Viewer
import org.springframework.stereotype.Service

// 기능: 진행 중인 Goal에 지시를 더한다. 하던 것을 이어 갈지는 서버가 코드를 다시 보고 정한다(AdvanceGoals).
@Service
@ConditionalOnAppMode
class ReviseGoal(
    private val projectAccess: ProjectAccess,
    private val goalReader: GoalReader,
    private val goalReviser: GoalReviser,
) {
    fun execute(viewer: Viewer, projectId: ProjectId, id: GoalId, instruction: String): GoalView {
        val project: Project = projectAccess.get(viewer, projectId)
        goalReviser.revise(goalReader.find(project, id).id, instruction, viewer.login)?.let { throw it.toException() }
        return goalReader.read(project, id)
    }
}
