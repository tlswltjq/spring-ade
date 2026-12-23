package com.ade.application

import com.ade.domain.InterruptedTaskFinisher
import org.springframework.stereotype.Service

// 기능: 서버가 멈출 때 실행 중이던 작업을 끝낸다. 끝낸 작업의 수를 돌려준다.
@Service
class FinishInterruptedTasks(
    private val interruptedTaskFinisher: InterruptedTaskFinisher,
) {
    fun execute(): Int = interruptedTaskFinisher.finish()
}
