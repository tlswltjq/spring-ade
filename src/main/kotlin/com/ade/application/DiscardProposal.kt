package com.ade.application

import com.ade.domain.AnalysisId
import com.ade.domain.ProposalDecider
import org.springframework.stereotype.Service

// 기능: 분석이 낸 제안을 맡기지 않기로 하고 버린다.
@Service
class DiscardProposal(
    private val proposalDecider: ProposalDecider,
) {
    fun execute(id: AnalysisId, number: Int) = proposalDecider.discard(id, number)
}
