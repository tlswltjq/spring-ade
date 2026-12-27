package com.ade.application

import com.ade.ConditionalOnAppMode
import com.ade.domain.VerificationQueue
import org.springframework.stereotype.Service

// 기능: 서버가 멈출 때 실행 중이던 확인을 끝내고 그 수를 돌려준다. 다시 실행하지 않는다.
@Service
@ConditionalOnAppMode
class FinishInterruptedVerifications(
    private val verificationQueue: VerificationQueue,
) {
    fun execute(): Int = verificationQueue.finishInterrupted()
}
