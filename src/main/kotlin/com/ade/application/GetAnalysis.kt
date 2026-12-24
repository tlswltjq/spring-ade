package com.ade.application

import com.ade.domain.AnalysisId
import com.ade.domain.AnalysisReader
import com.ade.domain.AnalysisRecord
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional

// 기능: 분석과 그 제안 조회.
@Service
class GetAnalysis(
    private val analysisReader: AnalysisReader,
) {
    @Transactional(readOnly = true)
    fun execute(id: AnalysisId): AnalysisRecord = analysisReader.read(id)
}
