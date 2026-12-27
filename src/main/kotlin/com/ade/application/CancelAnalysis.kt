package com.ade.application

import com.ade.domain.AnalysisCanceler
import com.ade.domain.AnalysisId
import com.ade.domain.RecordAccess
import com.ade.domain.Viewer
import org.springframework.stereotype.Service

// 기능: 기다리거나 실행 중인 분석을 취소한다. 실행 중이면 멈추기를 기다리지 않고 돌아온다.
@Service
class CancelAnalysis(
    private val recordAccess: RecordAccess,
    private val analysisCanceler: AnalysisCanceler,
) {
    fun execute(id: AnalysisId, viewer: Viewer? = null) {
        recordAccess.requireChangeable(viewer, id)
        analysisCanceler.cancel(id)
    }
}
