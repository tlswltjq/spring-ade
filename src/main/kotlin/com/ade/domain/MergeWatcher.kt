package com.ade.domain

import com.ade.ConditionalOnWorker
import com.ade.storage.AutoMergeRepository
import com.ade.storage.ProjectAuditRepository
import com.ade.storage.ProjectRepository
import com.ade.storage.PullRequestRepository
import com.ade.storage.ReplyRepository
import java.time.Clock
import java.time.Duration
import java.time.Instant
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Component
import org.springframework.transaction.support.TransactionTemplate

// 스스로 병합한 commit의 CI를 본다. 실패하면 그 프로젝트의 자동 병합을 멈추고, 되돌리는 PR을 연다. 되돌릴지와 다시 켤지는 사람이 정한다.
@Component
@ConditionalOnWorker
class MergeWatcher(
    private val autoMergeRepository: AutoMergeRepository,
    private val autoMergeLock: AutoMergeLock,
    private val projectRepository: ProjectRepository,
    private val auditRepository: ProjectAuditRepository,
    private val pullRequestRepository: PullRequestRepository,
    private val taskReader: TaskReader,
    private val ciRuns: CiRuns,
    private val pullRequests: PullRequests,
    private val revertBranches: RevertBranches,
    private val pullRequestWriter: PullRequestWriter,
    private val replyRepository: ReplyRepository,
    private val projectGate: ProjectGate,
    private val transactionTemplate: TransactionTemplate,
    private val clock: Clock,
) {
    private val log: Logger = LoggerFactory.getLogger(javaClass)

    fun watch() = autoMergeRepository.findToWatch(BATCH).forEach {
        try {
            val task: Task = taskReader.read(it.taskId)
            if (it.after == AfterMerge.WATCHING) check(task, it) else openRevert(task, it)
        } catch (e: Exception) {
            rethrowIfInterrupted(e)
            // 1분마다 되풀이될 수 있어 stack trace는 남기지 않는다.
            log.warn("병합한 뒤의 일을 하지 못했다. 나중에 다시 한다: task={}, {}", it.taskId.value, e.toString())
        }
    }

    private fun check(task: Task, state: AutoMergeState) {
        val now: Instant = Instant.now(clock)
        fun isPast(limit: Duration): Boolean = state.updatedAt.isBefore(now.minus(limit))
        val after: AfterMerge? = when (ciRuns.readStatus(task.repository, checkNotNull(state.mergeCommit))) {
            CiStatus.FAILED -> AfterMerge.FAILED
            // 다른 workflow가 아직 시작하지 않았을 수 있다.
            CiStatus.PASSED -> AfterMerge.PASSED.takeIf { isPast(SETTLE_TIME) }
            CiStatus.STOPPED -> AfterMerge.UNKNOWN.takeIf { isPast(SETTLE_TIME) }
            null -> AfterMerge.UNKNOWN.takeIf { isPast(CI_START_LIMIT) }
            CiStatus.RUNNING -> AfterMerge.UNKNOWN.takeIf { isPast(CI_LIMIT) }
        }
        when (after) {
            null -> {}
            AfterMerge.FAILED -> halt(task)
            else -> transactionTemplate.executeWithoutResult { autoMergeRepository.saveAfter(task.id, after) }
        }
        if (after == AfterMerge.FAILED) openRevert(task, state)
    }

    // 규칙을 다시 보고 병합을 시키는 사이에 끼어들지 않게 잠근다(AutoMergeLock).
    private fun halt(task: Task) {
        val projectId: ProjectId = checkNotNull(task.projectId)
        val number: Int = checkNotNull(pullRequestRepository.find(task.id)).number
        val now: Instant = Instant.now(clock)
        val reason = "PR ${number}을 병합한 뒤 기준 branch의 CI가 실패했습니다."
        log.warn("병합한 뒤 CI가 실패해 자동 병합을 멈춘다: task={}, pr={}", task.id.value, number)
        autoMergeLock.locking {
            transactionTemplate.executeWithoutResult {
                projectRepository.lock(projectId)
                val policy: AutoMergePolicy = autoMergeRepository.findPolicy(projectId)
                // 사람이 이미 껐으면 그대로 둔다.
                if (policy.enabled) {
                    autoMergeRepository.savePolicy(projectId, policy.copy(enabled = false, version = policy.version + 1, haltedReason = reason), now)
                    auditRepository.append("AUTO_MERGE_HALTED", reason, now, projectId = projectId)
                }
                autoMergeRepository.saveAfter(task.id, AfterMerge.FAILED)
            }
        }
    }

    // 되돌리는 PR은 스스로 병합하지 않는다. CI가 우연히 실패했을 수도 있다.
    private fun openRevert(task: Task, state: AutoMergeState) {
        if (!projectGate.isWritable(task.repository)) return
        val number: Int = checkNotNull(pullRequestRepository.find(task.id)).number
        val commit: String = checkNotNull(state.mergeCommit)
        val branch = "ade/revert-${task.id.value}"
        var url: String? = null
        var failure: String? = null
        try {
            // 연 뒤 저장하기 전에 서버가 멈췄으면 이미 있다.
            url = pullRequests.find(task.repository, branch) ?: when (val pushed: RevertPush = revertBranches.push(task.repository, task.baseBranch, commit, branch, pullRequestWriter.revertMessage(task, number, commit))) {
                RevertPush.Pushed -> pullRequests.open(task.repository, branch, task.baseBranch, pullRequestWriter.revertTitle(task, number), pullRequestWriter.revertBody(task, number, commit))
                is RevertPush.Failed -> null.also { failure = pushed.reason }
            }
        } catch (e: PullRequestRejectedException) {
            // 답을 받지 못한 앞의 요청이 방금 처리됐을 수 있다.
            url = pullRequests.find(task.repository, branch)
            failure = "GitHub가 PR을 거절했습니다(${e.reason}).".takeIf { url == null }
        }
        transactionTemplate.executeWithoutResult {
            autoMergeRepository.saveRevert(task.id, url, failure?.take(MAX_REASON_LENGTH))
            replyRepository.append(Reply.of(task.repository, number, pullRequestWriter.mergeFailed(commit, url, failure), Instant.now(clock)))
        }
    }

    companion object {
        private const val BATCH = 50
        private val SETTLE_TIME: Duration = Duration.ofMinutes(10)
        private val CI_START_LIMIT: Duration = Duration.ofMinutes(30)
        private val CI_LIMIT: Duration = Duration.ofDays(1)
        private const val MAX_REASON_LENGTH = 500
    }
}
