package com.ade.application

import com.ade.domain.AnalysisContinuer
import com.ade.domain.AnalysisId
import com.ade.domain.RecordAccess
import com.ade.domain.Viewer
import org.springframework.stereotype.Service

// 기능: 제안 없이 질문만 낸 분석에 답하지 않기로 한다. 할 일에서 빠지고 기록은 남는다.
@Service
class DismissAnalysis(
    private val recordAccess: RecordAccess,
    private val analysisContinuer: AnalysisContinuer,
) {
    fun execute(id: AnalysisId, viewer: Viewer? = null) {
        recordAccess.requireChangeable(viewer, id)
        analysisContinuer.dismiss(id)
    }
}
