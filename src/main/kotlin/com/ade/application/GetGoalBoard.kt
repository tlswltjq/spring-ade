package com.ade.application

import com.ade.ConditionalOnAppMode
import com.ade.domain.GoalBoard
import com.ade.domain.GoalReader
import com.ade.domain.ProjectAccess
import com.ade.domain.ProjectId
import com.ade.domain.Viewer
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional

// 기능: 프로젝트의 첫 화면에 보여 줄 Goal과, 새로 시작하면 어디까지 하는지를 조회.
@Service
@ConditionalOnAppMode
class GetGoalBoard(
    private val projectAccess: ProjectAccess,
    private val goalReader: GoalReader,
) {
    @Transactional(readOnly = true)
    fun execute(viewer: Viewer, projectId: ProjectId): GoalBoard = goalReader.readBoard(projectAccess.get(viewer, projectId))
}
