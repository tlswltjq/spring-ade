package com.ade.application

import com.ade.domain.Analysis
import com.ade.domain.AnalysisContinuer
import com.ade.domain.AnalysisId
import com.ade.domain.RecordAccess
import com.ade.domain.Viewer
import org.springframework.stereotype.Service

// 기능: 제안 없이 질문만 낸 분석에 모두 답한 뒤, 그 답을 넘겨 이어서 분석한다. 새로 맡긴 분석을 돌려준다.
@Service
class ContinueAnalysis(
    private val recordAccess: RecordAccess,
    private val analysisContinuer: AnalysisContinuer,
) {
    fun execute(id: AnalysisId, viewer: Viewer? = null): Analysis {
        recordAccess.requireChangeable(viewer, id)
        return analysisContinuer.proceed(id)
    }
}
