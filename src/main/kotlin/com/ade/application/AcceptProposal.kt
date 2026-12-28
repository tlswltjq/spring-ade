package com.ade.application

import com.ade.domain.AnalysisId
import com.ade.domain.ProposalDecider
import com.ade.domain.RecordAccess
import com.ade.domain.Submission
import com.ade.domain.TaskId
import com.ade.domain.Viewer
import org.springframework.stereotype.Service

// 기능: 분석이 낸 제안을 작업으로 맡긴다. 그대로, 또는 범위와 지시를 고쳐서 맡긴다.
@Service
class AcceptProposal(
    private val recordAccess: RecordAccess,
    private val proposalDecider: ProposalDecider,
) {
    fun execute(id: AnalysisId, number: Int, scope: String?, instruction: String?, agent: String?, after: List<TaskId>?, viewer: Viewer? = null): Submission {
        recordAccess.requireChangeable(viewer, id)
        return proposalDecider.accept(id, number, scope, instruction, agent, after)
    }
}
