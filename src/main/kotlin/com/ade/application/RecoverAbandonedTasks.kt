package com.ade.application

import com.ade.ConditionalOnWorker
import com.ade.domain.InterruptedTaskRecoverer
import com.ade.domain.Recovery
import org.springframework.stereotype.Service

// 기능: 실행의 끝을 저장하지 못해 RUNNING으로 남은 작업을 다시 기다리게 하고, 차지하던 자원의 자리를 돌려준다.
@Service
@ConditionalOnWorker
class RecoverAbandonedTasks(
    private val interruptedTaskRecoverer: InterruptedTaskRecoverer,
) {
    fun execute(): Recovery = interruptedTaskRecoverer.recoverAbandoned()
}
