package com.ade.application

import com.ade.domain.AnalysisFinisher
import org.springframework.stereotype.Service

// 기능: 서버가 멈출 때 실행 중이던 분석을 끝내고 그 수를 돌려준다. 다시 실행하지 않는다.
@Service
class FinishInterruptedAnalyses(
    private val analysisFinisher: AnalysisFinisher,
) {
    fun execute(): Int = analysisFinisher.finishInterrupted()
}
