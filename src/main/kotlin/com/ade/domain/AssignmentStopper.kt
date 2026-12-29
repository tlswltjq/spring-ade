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

    fun stopReleased() = issueAssignmentRepository.findHeld().groupBy { it.repository.key }.values.forEach { held ->
        val repository: RepositoryRef = held.first().repository
        try {
            stopReleased(repository, held)
        } catch (e: Exception) {
            rethrowIfInterrupted(e)
            log.warn("이슈의 라벨을 확인하지 못해 작업을 그대로 둔다: repo={}, {}", repository.name, e.toString())
        }
    }

    // 라벨이 붙은 이슈의 목록을 한 번에 읽고, 목록에 없는 것만 하나씩 확인한다.
    private fun stopReleased(repository: RepositoryRef, held: List<IssueAssignment>) {
        val labeled: Set<Int> = issueTracker.findOpen(repository, IssueLabel.ADE).filter { it.isForAde }.map { it.number }.toSet()
        forEachIssue(
            held.filter { it.issueNumber !in labeled },
            onFailure = { it, e -> log.warn("이슈의 라벨을 확인하지 못해 작업을 그대로 둔다: repo={}, issue={}, {}", repository.name, it.issueNumber, e.toString()) },
        ) { if (issueTracker.find(repository, it.issueNumber)?.isForAde != true) stop(it) }
    }

    private fun stop(assignment: IssueAssignment) {
        val id: TaskId = checkNotNull(assignment.taskId)
        // GitHub를 읽는 사이에 사람이 다시 시도했거나 라벨을 다시 붙였을 수 있다.
        val latest: IssueAssignment? = issueAssignmentRepository.findByTask(id)
        if (latest?.id != assignment.id || latest.isReleased) return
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
