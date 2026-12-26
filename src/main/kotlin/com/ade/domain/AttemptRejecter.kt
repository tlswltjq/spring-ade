package com.ade.domain

import com.ade.storage.TaskAttemptRepository
import org.springframework.stereotype.Component
import org.springframework.transaction.annotation.Transactional

// agent의 결과를 쓰지 않기로 하고 작업을 FAILED로 끝낸다. 작업을 다시 맡기면 agent를 새로 실행한다.
// 검증을 통과하지 못한 결과는 이어서 고치므로 여기에 오지 않는다(FailedCheckRecorder).
// 결과와 상관없는 실패(예: GitHub에 닿지 않아 push하지 못했다)에는 쓰지 않는다. 그때는 다시 맡기면 이 결과를 이어 쓴다.
@Component
class AttemptRejecter(
    private val taskAttemptRepository: TaskAttemptRepository,
    private val taskMover: TaskMover,
) {
    // 버리는 결과는 언제나 마지막 시도의 것이다.
    @Transactional
    fun reject(task: Task, failure: TaskFailure) {
        taskAttemptRepository.reject(taskAttemptRepository.findAll(task.id).last().id, failure.reason)
        taskMover.move(task, TaskStatus.FAILED, failure)
    }
}
