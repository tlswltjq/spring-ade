package com.ade.domain

import com.ade.storage.AnalysisRepository
import org.springframework.stereotype.Component

// 분석과 그 제안을 읽는다.
@Component
class AnalysisReader(
    private val analysisRepository: AnalysisRepository,
) {
    fun read(id: AnalysisId): AnalysisRecord = analysisRepository.findRecord(id) ?: throw AnalysisNotFoundException()

    // 에이전트의 이름 순서로, 한 에이전트에서는 새 버전부터다.
    fun readSummaries(): List<AnalysisSummary> = analysisRepository.findSummaries()

    // 실행 중에 취소를 받았는지.
    fun isCancelRequested(id: AnalysisId): Boolean = analysisRepository.isCancelRequested(id)
}
