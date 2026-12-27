package com.ade.domain

import com.ade.storage.TaskAttemptRepository
import org.springframework.stereotype.Component
import org.springframework.transaction.annotation.Transactional

// 검증을 통과하지 못한 시도를 적고 작업을 다시 기다리게 한다. 다음 시도가 고친 것을 이어받아 실패한 검증을 고친다(TaskPreparer).
// max-fixes번 고쳐도 통과하지 못했으면 FAILED로 끝내고 사람을 기다린다.
@Component
class FailedCheckRecorder(
    private val taskAttemptRepository: TaskAttemptRepository,
    private val taskFixReader: TaskFixReader,
    private val taskMover: TaskMover,
    private val policy: FixPolicy,
) {
    // reason은 사람이 읽을 이유고, output은 다음 agent가 읽을 실패한 검증과 그 출력이다. 실행하기 전에 걸렸으면 verification이 없다.
    @Transactional
    fun record(attempt: TaskAttempt, task: Task, reason: String, output: String, verification: Verification? = null) {
        taskAttemptRepository.saveVerification(attempt.id, verification)
        taskAttemptRepository.reject(attempt.id, reason, checkFailure = output)
        when {
            countFailures(task) <= policy.maxFixes -> taskMover.move(task, TaskStatus.QUEUED)
            else -> taskMover.move(task, TaskStatus.FAILED, TaskFailure(FailureCause.CHECK_FAILED, reason))
        }
    }

    // 사람이 새로 시킨 일 때문에 실패할 수 있어 그 뒤부터 다시 센다. CI 실패를 고친 횟수와는 따로 센다(CiFixStarter).
    private fun countFailures(task: Task): Int {
        val lastRequest: Int = taskFixReader.findAll(task.id).lastOrNull { it.cause is FixCause.ReviewRequest }?.number ?: 0
        return taskAttemptRepository.findAll(task.id).count { it.checkFailure != null && it.fixNumber >= lastRequest }
    }
}
