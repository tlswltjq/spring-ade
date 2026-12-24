package com.ade.api

import com.ade.domain.AnalysisStatus
import com.ade.domain.AnalysisSummary
import com.ade.domain.ProposalDecisionType
import java.math.BigDecimal

// 에이전트의 버전 하나가 끝낸 분석을 모은 것. 비용은 모두 가격표로 계산한 추정이다.
class AnalysisSummaryResponse(
    val agent: String,
    val agentVersion: Int,
    val model: String,
    val analyses: AnalysisCounts,
    val proposals: ProposalCounts,
    val inputTokens: Long,
    val outputTokens: Long,
    val cacheReadTokens: Long,
    val cacheWriteTokens: Long,
    val estimatedCostUsd: BigDecimal?,
    // 쓴 양을 다 알지 못하는 분석의 수. 0이 아니면 위의 token과 비용은 실제보다 적을 수 있다.
    val unknownUsage: Int,
    // 쓴 양을 다 아는 분석 하나의 평균.
    val averageCostUsd: BigDecimal?,
    // 성공한 분석 하나가 걸린 시간의 평균.
    val averageSeconds: Long?,
) {
    companion object {
        fun from(summary: AnalysisSummary) = with(summary) {
            AnalysisSummaryResponse(
                agent = agentName,
                agentVersion = agentVersion,
                model = model,
                analyses = AnalysisCounts(
                    succeeded = analyses.getValue(AnalysisStatus.SUCCEEDED),
                    failed = analyses.getValue(AnalysisStatus.FAILED),
                    interrupted = analyses.getValue(AnalysisStatus.INTERRUPTED),
                    canceled = analyses.getValue(AnalysisStatus.CANCELED),
                ),
                proposals = ProposalCounts(
                    accepted = decisions.getValue(ProposalDecisionType.ACCEPTED),
                    edited = decisions.getValue(ProposalDecisionType.EDITED),
                    discarded = decisions.getValue(ProposalDecisionType.DISCARDED),
                    undecided = undecided,
                ),
                inputTokens = usage.inputTokens,
                outputTokens = usage.outputTokens,
                cacheReadTokens = usage.cacheReadTokens,
                cacheWriteTokens = usage.cacheWriteTokens,
                estimatedCostUsd = usage.estimatedCostUsd,
                unknownUsage = unknownUsage,
                averageCostUsd = averageCostUsd,
                averageSeconds = averageDuration?.toSeconds(),
            )
        }
    }
}

class AnalysisCounts(val succeeded: Int, val failed: Int, val interrupted: Int, val canceled: Int)

class ProposalCounts(val accepted: Int, val edited: Int, val discarded: Int, val undecided: Int)
