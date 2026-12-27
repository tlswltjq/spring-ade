package com.ade.application

import com.ade.domain.AnalysisId
import com.ade.domain.ProposalDecider
import com.ade.domain.RecordAccess
import com.ade.domain.Viewer
import org.springframework.stereotype.Service

// 기능: 분석이 낸 제안을 맡기지 않기로 하고 버린다.
@Service
class DiscardProposal(
    private val recordAccess: RecordAccess,
    private val proposalDecider: ProposalDecider,
) {
    fun execute(id: AnalysisId, number: Int, viewer: Viewer? = null) {
        recordAccess.requireChangeable(viewer, id)
        proposalDecider.discard(id, number)
    }
}
