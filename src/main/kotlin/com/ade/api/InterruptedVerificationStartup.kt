package com.ade.api

import com.ade.ConditionalOnAppMode
import com.ade.application.FinishInterruptedVerifications
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.SmartInitializingSingleton
import org.springframework.stereotype.Component

// Presentation 레이어. 서버의 시작이 Business를 호출한다. 부르는 때와 서버의 수에 관한 전제는 InterruptedTaskStartup과 같다.
// worker를 끈 서버에서도 부른다. 그러지 않으면 첫 설정을 확인하던 프로젝트가 VERIFYING으로 남는다.
@Component
@ConditionalOnAppMode
class InterruptedVerificationStartup(
    private val finishInterruptedVerifications: FinishInterruptedVerifications,
) : SmartInitializingSingleton {
    private val log: Logger = LoggerFactory.getLogger(javaClass)

    override fun afterSingletonsInstantiated() {
        val interrupted: Int = finishInterruptedVerifications.execute()
        if (interrupted > 0) log.warn("서버가 멈출 때 실행 중이던 프로젝트의 확인을 끝냈다: {}건", interrupted)
    }
}
