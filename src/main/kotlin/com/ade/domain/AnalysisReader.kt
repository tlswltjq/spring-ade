package com.ade.domain

import com.ade.storage.AnalysisRepository
import org.springframework.stereotype.Component

// 분석과 그 제안을 읽는다.
@Component
class AnalysisReader(
    private val analysisRepository: AnalysisRepository,
) {
    fun read(id: AnalysisId): AnalysisRecord = analysisRepository.findRecord(id) ?: throw AnalysisNotFoundException()

    // 실행 중에 취소를 받았는지.
    fun isCancelRequested(id: AnalysisId): Boolean = analysisRepository.isCancelRequested(id)
}
