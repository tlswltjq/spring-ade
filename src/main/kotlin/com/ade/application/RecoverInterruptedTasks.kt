package com.ade.application

import com.ade.domain.InterruptedTaskRecoverer
import com.ade.domain.Recovery
import org.springframework.stereotype.Service

// 기능: 서버가 멈출 때 실행 중이던 작업을 다시 기다리게 한다.
@Service
class RecoverInterruptedTasks(
    private val interruptedTaskRecoverer: InterruptedTaskRecoverer,
) {
    fun execute(): Recovery = interruptedTaskRecoverer.recover()
}
