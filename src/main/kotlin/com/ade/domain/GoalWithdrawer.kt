package com.ade.domain

import com.ade.ConditionalOnAppMode
import com.ade.ConditionalOnWorker
import com.ade.storage.PullRequestRepository
import com.ade.storage.ReplyRepository
import com.ade.storage.TaskRepository
import java.time.Clock
import java.time.Instant
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Component
import org.springframework.transaction.support.TransactionTemplate

// 지시가 바뀌어 하지 않기로 한 이슈(GoalIssueStatus.WITHDRAWN)의 작업을 취소하고 PR을 닫는다. 이미 병합했으면 그대로 둔다. branch는 지우지 않으므로 사람이 PR을 다시 열 수 있다.
// 그동안 서버는 이 Goal의 PR을 병합하지 않는다(Goal.revisingSince). 트랜잭션 밖에서 부른다.
@Component
@ConditionalOnAppMode
@ConditionalOnWorker
class GoalWithdrawer(
    private val goalStopper: GoalStopper,
    private val taskRepository: TaskRepository,
    private val pullRequestRepository: PullRequestRepository,
    private val pullRequests: PullRequests,
    private val pullRequestTracker: PullRequestTracker,
    private val replyRepository: ReplyRepository,
    private val goalIssueWriter: GoalIssueWriter,
    private val clock: Clock,
    private val transactionTemplate: TransactionTemplate,
) {
    private val log: Logger = LoggerFactory.getLogger(javaClass)

    // 한 이슈에 작업이 여럿일 수 있다(별도 작업). 모두 본다. 여러 번 불러도 된다. since보다 먼저 병합한 것은 MERGED로 보지 않는다.
    fun withdraw(goal: Goal, repository: RepositoryRef, issue: GoalIssue, since: Instant): Withdrawal {
        val tasks: List<Task> = issue.issue.number?.let { taskRepository.findAll(repository, it) }.orEmpty().filter { it.kind == TaskKind.CHANGE && (it.goalId == goal.id || it.id == issue.taskId) }
        val results: List<Withdrawal> = tasks.map { withdrawSafely(repository, issue, it.id, since) }
        return listOf(Withdrawal.PENDING, Withdrawal.MERGED).find { it in results } ?: Withdrawal.CLOSED
    }

    // 하나를 닫지 못해도 나머지는 닫는다.
    private fun withdrawSafely(repository: RepositoryRef, issue: GoalIssue, id: TaskId, since: Instant): Withdrawal = try {
        withdraw(repository, issue, id, since)
    } catch (e: Exception) {
        rethrowIfInterrupted(e)
        log.warn("하지 않기로 한 PR을 닫지 못했다. 나중에 다시 한다: task={}, {}", id.value, e.toString())
        Withdrawal.PENDING
    }

    private fun withdraw(repository: RepositoryRef, issue: GoalIssue, id: TaskId, since: Instant): Withdrawal {
        goalStopper.cancel(id)
        // 아직 멈추지 않은 작업은 PR을 열 수 있다.
        if (taskRepository.find(id)?.status?.isEnded == false) return Withdrawal.PENDING
        // 그사이 사람이 병합하거나 닫았으면 닫지 않는다.
        if (stateOf(id) == PullRequestState.OPEN) pullRequestTracker.refresh(id)
        if (stateOf(id) == PullRequestState.OPEN) close(repository, issue, id)
        return if (pullRequestRepository.find(id)?.takeIf { it.state == PullRequestState.MERGED }?.endedAt?.isAfter(since) == true) Withdrawal.MERGED else Withdrawal.CLOSED
    }

    private fun close(repository: RepositoryRef, issue: GoalIssue, id: TaskId) {
        val number: Int = checkNotNull(pullRequestRepository.find(id)).number
        // 까닭부터 적는다. 닫고 나서 적으려다 서버가 멈추면 다시 켰을 때 닫힌 PR만 보고 지나간다. 다시 해도 하나다.
        transactionTemplate.executeWithoutResult { replyRepository.appendIfAbsent(Reply.once("withdraw ${issue.id} ${id.value}", repository, number, goalIssueWriter.withdrawn(issue), Instant.now(clock))) }
        pullRequests.close(repository, number)
        log.info("지시가 바뀌어 PR을 닫았다: task={}, pr={}", id.value, number)
        pullRequestTracker.refresh(id)
    }

    private fun stateOf(id: TaskId): PullRequestState? = pullRequestRepository.find(id)?.state
}

enum class Withdrawal {
    // 아직 멈추지 않은 작업이나 닫지 못한 PR이 있다.
    PENDING,

    // 더 할 것이 없다.
    CLOSED,

    // 그만두기 전에 병합된 것이 있다. 더 할 것은 없다.
    MERGED,
}
