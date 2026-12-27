package com.ade.application

import com.ade.domain.AnalysisBoard
import com.ade.domain.AnalysisFilter
import com.ade.domain.AnalysisReader
import com.ade.domain.RecordAccess
import com.ade.domain.Viewer
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional

// 기능: 분석의 목록 조회.
@Service
class GetAnalysisBoard(
    private val recordAccess: RecordAccess,
    private val analysisReader: AnalysisReader,
) {
    @Transactional(readOnly = true)
    fun execute(viewer: Viewer?, filter: AnalysisFilter): AnalysisBoard = analysisReader.readBoard(recordAccess.scopeOf(viewer), filter)
}
