package com.ade.api

import com.ade.application.RecoverInterruptedTasks
import com.ade.domain.Recovery
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.SmartInitializingSingleton
import org.springframework.stereotype.Component

// Presentation 레이어. HTTP 요청 대신 서버의 시작이 Business를 호출한다.
// scheduler와 HTTP 서버는 모든 bean을 만든 뒤에 움직인다. 그 전에 끝내야 새로 꺼낸 작업을 건드리지 않는다.
// 이 DB를 쓰는 서버가 하나라고 본다(#1). 서버가 둘이면 다른 서버가 실행 중인 작업까지 다시 꺼낸다.
@Component
class InterruptedTaskStartup(
    private val recoverInterruptedTasks: RecoverInterruptedTasks,
) : SmartInitializingSingleton {
    private val log: Logger = LoggerFactory.getLogger(javaClass)

    override fun afterSingletonsInstantiated() {
        val recovery: Recovery = recoverInterruptedTasks.execute()
        if (recovery.resumed + recovery.failed + recovery.canceled > 0) {
            log.warn(
                "서버가 멈출 때 실행 중이던 작업: 이어 갈 것 {}건, 여러 번 끊겨 FAILED로 끝낸 것 {}건, 취소를 받아 둔 것 {}건",
                recovery.resumed, recovery.failed, recovery.canceled,
            )
        }
    }
}
