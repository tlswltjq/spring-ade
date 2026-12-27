package com.ade.application

import com.ade.domain.AnalysisId
import com.ade.domain.DiscardEffect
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
    // shown은 버리면 순서가 어떻게 바뀌는지 사람이 본 것이다. 보여 주지 않았으면 null이다.
    fun execute(id: AnalysisId, number: Int, viewer: Viewer? = null, shown: DiscardEffect? = null) {
        recordAccess.requireChangeable(viewer, id)
        proposalDecider.discard(id, number, shown)
    }
}
