package com.ade.api

import com.ade.application.FinishInterruptedAnalyses
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.SmartInitializingSingleton
import org.springframework.stereotype.Component

// Presentation 레이어. 서버의 시작이 Business를 호출한다. 부르는 때와 서버의 수에 관한 전제는 InterruptedTaskStartup과 같다.
// worker를 끈 서버에서도 부른다. 그러지 않으면 끊긴 분석이 RUNNING으로 남아 예산을 잡아 둔다.
@Component
class InterruptedAnalysisStartup(
    private val finishInterruptedAnalyses: FinishInterruptedAnalyses,
) : SmartInitializingSingleton {
    private val log: Logger = LoggerFactory.getLogger(javaClass)

    override fun afterSingletonsInstantiated() {
        val interrupted: Int = finishInterruptedAnalyses.execute()
        if (interrupted > 0) log.warn("서버가 멈출 때 실행 중이던 분석을 INTERRUPTED로 끝냈다: {}건", interrupted)
    }
}
