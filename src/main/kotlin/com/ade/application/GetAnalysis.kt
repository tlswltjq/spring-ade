package com.ade.application

import com.ade.domain.AnalysisDetail
import com.ade.domain.AnalysisId
import com.ade.domain.AnalysisReader
import com.ade.domain.AnalysisRecord
import com.ade.domain.WaitReader
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional

// 기능: 분석과 그 제안, 기다리는 이유 조회.
@Service
class GetAnalysis(
    private val analysisReader: AnalysisReader,
    private val waitReader: WaitReader,
) {
    @Transactional(readOnly = true)
    fun execute(id: AnalysisId): AnalysisDetail {
        val record: AnalysisRecord = analysisReader.read(id)
        return AnalysisDetail(record, waitReader.find(record.analysis))
    }
}
