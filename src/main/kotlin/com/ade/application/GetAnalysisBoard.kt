package com.ade.application

import com.ade.domain.AnalysisBoard
import com.ade.domain.AnalysisFilter
import com.ade.domain.AnalysisReader
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional

// 기능: 분석의 목록 조회.
@Service
class GetAnalysisBoard(
    private val analysisReader: AnalysisReader,
) {
    @Transactional(readOnly = true)
    fun execute(filter: AnalysisFilter): AnalysisBoard = analysisReader.readBoard(filter)
}
