package com.ade.domain

import com.ade.ConditionalOnAppMode
import com.ade.ConditionalOnWorker
import com.ade.storage.IssueAssignmentRepository
import java.time.Clock
import java.time.Instant
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Component
import org.springframework.transaction.support.TransactionTemplate

// `ade` 라벨을 떼거나 이슈를 닫거나 담당자를 지정하면, 그 라벨로 시작한 작업을 취소한다. 이미 PR을 연 작업은 그대로 둔다.
// 이슈 자동 처리를 끄거나 프로젝트를 멈춰도 이미 시작한 작업은 이어지므로, 설정과 상관없이 한다.
@Component
@ConditionalOnAppMode
@ConditionalOnWorker
class AssignmentStopper(
    private val issueAssignmentRepository: IssueAssignmentRepository,
    private val issueTracker: IssueTracker,
    private val taskCanceler: TaskCanceler,
    private val transactionTemplate: TransactionTemplate,
    private val clock: Clock,
) {
    private val log: Logger = LoggerFactory.getLogger(javaClass)

    fun stopReleased() = forEachIssue(
        issueAssignmentRepository.findHeld(),
        onFailure = { held, e -> log.warn("이슈의 라벨을 확인하지 못해 작업을 그대로 둔다: repo={}, issue={}, {}", held.repository.name, held.issueNumber, e.toString()) },
    ) { held ->
        if (issueTracker.find(held.repository, held.issueNumber)?.isForAde != true) stop(held)
    }

    private fun stop(assignment: IssueAssignment) {
        val id: TaskId = checkNotNull(assignment.taskId)
        try {
            taskCanceler.cancel(id)
        } catch (_: TaskNotCancelableException) {
            // 그사이 끝났거나 이미 멈추는 중이거나, push를 시작했다. push하기 전에 서버가 멈추면 처음부터 다시 하므로 다음에 또 본다.
            return
        }
        log.info("이슈의 `ade` 라벨이 없어 작업을 취소했다: repo={}, issue={}", assignment.repository.name, assignment.issueNumber)
        transactionTemplate.executeWithoutResult { issueAssignmentRepository.release(id, Instant.now(clock)) }
    }
}
