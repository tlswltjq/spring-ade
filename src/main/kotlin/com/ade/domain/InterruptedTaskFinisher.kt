package com.ade.domain

import com.ade.storage.TaskAttemptRepository
import com.ade.storage.TaskRepository
import java.time.Clock
import java.time.Instant
import org.springframework.stereotype.Component
import org.springframework.transaction.annotation.Transactional

// 서버가 멈출 때 RUNNING이던 작업과 시도를 끝낸다. 자동으로 이어 가지 않는다(#15).
@Component
class InterruptedTaskFinisher(
    private val taskRepository: TaskRepository,
    private val taskAttemptRepository: TaskAttemptRepository,
    private val clock: Clock,
) {
    // 끝낸 작업의 수를 돌려준다. PUSHED는 건드리지 않는다. PR이 이미 열렸을 수 있어 GitHub를 보고 정한다(PushedTaskSettler).
    @Transactional
    fun finish(): Int {
        val now: Instant = Instant.now(clock)
        taskAttemptRepository.finishRunning(AttemptStatus.INTERRUPTED, REASON, now)
        return taskRepository.failRunning(REASON, now)
    }

    companion object {
        private const val REASON = "실행 중에 서버가 멈췄습니다."
    }
}
