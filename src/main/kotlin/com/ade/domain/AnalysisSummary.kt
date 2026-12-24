package com.ade.domain

import java.math.BigDecimal
import java.time.Duration

// 에이전트의 버전 하나가 끝낸 분석을 모은 것. 지시나 모델을 바꾸면 버전이 올라가므로, 버전끼리 비교해 나아졌는지 본다.
class AnalysisSummary(
    val agentName: String,
    val agentVersion: Int,
    val model: String,
    // 끝난 모양마다의 분석 수. 시작하지 않고 끝난 분석은 어느 버전의 것도 아니어서 세지 않는다.
    val analyses: Map<AnalysisStatus, Int>,
    // 사람이 어떻게 했는지에 따른 제안 수. 아직 정하지 않은 것은 undecided다.
    val decisions: Map<ProposalDecisionType, Int>,
    val undecided: Int,
    // 읽은 만큼 더한 것. 쓴 양을 모르는 분석이 있으면(unknownUsage) 실제는 더 많을 수 있다.
    val usage: ModelUsage,
    // 모델을 불렀을 수 있지만 쓴 양을 다 알지 못하는 분석의 수.
    val unknownUsage: Int,
    // 쓴 양을 다 아는 분석 하나의 평균. 그런 분석이 없으면 없다.
    val averageCostUsd: BigDecimal?,
    // 성공한 분석 하나가 걸린 시간의 평균. 성공한 것이 없으면 없다.
    val averageDuration: Duration?,
)
