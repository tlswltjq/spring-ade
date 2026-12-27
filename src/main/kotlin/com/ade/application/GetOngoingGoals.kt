package com.ade.application

import com.ade.ConditionalOnAppMode
import com.ade.domain.Goal
import com.ade.domain.GoalReader
import com.ade.domain.ProjectAccess
import com.ade.domain.Viewer
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional

// 기능: 볼 수 있는 모든 프로젝트의 끝나지 않은 Goal을 조회.
@Service
@ConditionalOnAppMode
class GetOngoingGoals(
    private val projectAccess: ProjectAccess,
    private val goalReader: GoalReader,
) {
    @Transactional(readOnly = true)
    fun execute(viewer: Viewer): List<Goal> = goalReader.findOngoing(projectAccess.findAll(viewer))
}
