package com.ade.application

import com.ade.domain.AnalysisReader
import com.ade.domain.AnalysisSummary
import com.ade.domain.RecordAccess
import com.ade.domain.Viewer
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional

// 기능: 끝난 분석의 결과와 비용을 에이전트의 버전마다 모아 조회.
@Service
class GetAnalysisSummaries(
    private val recordAccess: RecordAccess,
    private val analysisReader: AnalysisReader,
) {
    @Transactional(readOnly = true)
    fun execute(viewer: Viewer?): List<AnalysisSummary> = analysisReader.readSummaries(recordAccess.scopeOf(viewer))
}
