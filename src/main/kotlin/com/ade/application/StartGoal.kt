package com.ade.application

import com.ade.ConditionalOnAppMode
import com.ade.domain.GoalSubmission
import com.ade.domain.ProjectAccess
import com.ade.domain.ProjectId
import com.ade.domain.ProjectWorkSubmitter
import com.ade.domain.SubmissionKey
import com.ade.domain.Viewer
import org.springframework.stereotype.Service

// 기능: 프로젝트에 지시 하나를 적어 시작한다. 같은 key로 다시 요청하면 앞의 것을 돌려준다. 이슈로 나누는 것은 서버가 이어서 한다(AdvanceGoals).
@Service
@ConditionalOnAppMode
class StartGoal(
    private val projectAccess: ProjectAccess,
    private val projectWorkSubmitter: ProjectWorkSubmitter,
) {
    fun execute(viewer: Viewer, projectId: ProjectId, key: SubmissionKey, instruction: String): GoalSubmission =
        projectWorkSubmitter.submitGoal(viewer, projectAccess.get(viewer, projectId), key, instruction)
}
