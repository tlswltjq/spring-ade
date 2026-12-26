package com.ade.application

import com.ade.domain.InterruptedTaskRecoverer
import com.ade.domain.Recovery
import com.ade.domain.RestorationSettler
import org.springframework.stereotype.Service

// 기능: 서버가 멈출 때 실행 중이던 작업을 다시 기다리게 한다. DB를 백업에서 되살렸으면 기다리는 일을 모두 정리한다.
@Service
class RecoverInterruptedTasks(
    private val interruptedTaskRecoverer: InterruptedTaskRecoverer,
    private val restorationSettler: RestorationSettler,
) {
    fun execute(): Recovery = interruptedTaskRecoverer.recover().also { restorationSettler.settle() }
}
