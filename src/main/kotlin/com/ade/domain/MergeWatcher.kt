package com.ade.domain

import com.ade.ConditionalOnWorker
import com.ade.storage.AutoMergeRepository
import com.ade.storage.BaseCiRepository
import com.ade.storage.InquiryRepository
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

// 스스로 병합한 commit의 CI를 본다. 실패하면 그 프로젝트의 자동 병합을 멈추고(밖에서 연 PR은 판정만 한다), 되돌리는 PR을 연다. 되돌릴지와 다시 켤지는 사람이 정한다.
@Component
@ConditionalOnWorker
class MergeWatcher(
    private val autoMergeRepository: AutoMergeRepository,
    private val baseCiRepository: BaseCiRepository,
    private val autoMergeLock: AutoMergeLock,
    private val projectRepository: ProjectRepository,
    private val auditRepository: ProjectAuditRepository,
    private val pullRequestRepository: PullRequestRepository,
    private val taskReader: TaskReader,
    private val ciRuns: CiRuns,
    private val pullRequests: PullRequests,
    private val revertBranches: RevertBranches,
    private val pullRequestWriter: PullRequestWriter,
    private val issueTitles: IssueTitles,
    private val replyRepository: ReplyRepository,
    private val inquiryRepository: InquiryRepository,
    private val projectGate: ProjectGate,
    private val inquiryDesk: InquiryDesk,
    private val transactionTemplate: TransactionTemplate,
    private val clock: Clock,
) {
    private val log: Logger = LoggerFactory.getLogger(javaClass)

    fun watch() = autoMergeRepository.findToWatch(Instant.now(clock), BATCH).forEach {
        val task: Task = taskReader.read(it.taskId)
        try {
            if (it.after == AfterMerge.WATCHING) check(task, it) else openRevert(task, it)
            autoMergeRepository.markWatched(task.id, Instant.now(clock))
        } catch (e: Exception) {
            rethrowIfInterrupted(e)
            // 되풀이될 수 있어 stack trace는 남기지 않는다.
            log.warn("병합한 뒤의 일을 하지 못했다. 나중에 다시 한다: task={}, {}", task.id.value, e.toString())
            postpone(task, checkNotNull(autoMergeRepository.find(task.id)))
        }
    }

    // GitHub에 닿지 않으면 잠시 뒤에 다시 한다. 하루 동안 하지 못하면 그만둔다.
    private fun postpone(task: Task, state: AutoMergeState) {
        val now: Instant = Instant.now(clock)
        val since: Instant = autoMergeRepository.postpone(task.id, now, now.plus(RETRY_DELAY))
        when {
            since.isAfter(now.minus(RETRY_LIMIT)) -> {}
            state.after == AfterMerge.WATCHING -> transactionTemplate.executeWithoutResult { save(state, AfterMerge.UNKNOWN) }
            else -> finishRevert(task, checkNotNull(state.mergeCommit), url = null, "하루 동안 GitHub에 연결하지 못했습니다.")
        }
    }

    private fun check(task: Task, state: AutoMergeState) {
        val status: CiStatus? = ciRuns.readPushStatus(task.repository, task.baseBranch, checkNotNull(state.mergeCommit))
        when (val after: AfterMerge = AfterMerge.of(status, waited = Duration.between(state.updatedAt, Instant.now(clock)))) {
            AfterMerge.WATCHING -> {}
            AfterMerge.FAILED -> {
                halt(task, state)
                openRevert(task, state)
            }
            else -> transactionTemplate.executeWithoutResult { save(state, after) }
        }
    }

    // 화면과 목록은 누가 병합했든 pull_request에 적힌 것을 본다. 함께 적는다.
    private fun save(state: AutoMergeState, after: AfterMerge) {
        autoMergeRepository.saveAfter(state.taskId, after)
        baseCiRepository.save(state.taskId, state.mergeCommit, after, since = state.updatedAt, nextCheckAt = if (after == AfterMerge.FAILED) Instant.now(clock).plus(BaseCiWatcher.RECOVERY_INTERVAL) else null)
    }

    // 규칙을 다시 보고 병합을 시키는 사이에 끼어들지 않게 잠근다(AutoMergeLock).
    private fun halt(task: Task, state: AutoMergeState) {
        val projectId: ProjectId = checkNotNull(task.projectId)
        val number: Int = checkNotNull(pullRequestRepository.find(task.id)).number
        val now: Instant = Instant.now(clock)
        log.warn("병합한 뒤 CI가 실패해 자동 병합을 멈춘다: task={}, pr={}", task.id.value, number)
        autoMergeLock.locking {
            transactionTemplate.executeWithoutResult {
                projectRepository.lock(projectId)
                val policy: AutoMergePolicy = autoMergeRepository.findPolicy(projectId)
                // 사람이 이미 껐으면 그대로 둔다.
                val mergesOutside: Boolean = policy.outside == OutsideReview.MERGE
                val reason: String = haltReason(number) + if (mergesOutside) OUTSIDE_HALTED else ""
                if (policy.enabled || mergesOutside) {
                    autoMergeRepository.savePolicy(projectId, policy.copy(enabled = false, version = policy.version + 1, haltedReason = reason, outside = if (mergesOutside) OutsideReview.REVIEW else policy.outside), now)
                    if (mergesOutside) inquiryDesk.withdrawMergeQuestions(projectId)
                    auditRepository.append("AUTO_MERGE_HALTED", reason, now, projectId = projectId)
                }
                save(state, AfterMerge.FAILED)
            }
        }
    }

    // 되돌리는 PR은 스스로 병합하지 않는다. CI가 우연히 실패했을 수도 있다.
    private fun openRevert(task: Task, state: AutoMergeState) {
        if (!projectGate.isWritable(task.repository)) return
        val commit: String = checkNotNull(state.mergeCommit)
        val revert: Revert = revert(task, commit, branch = "ade/revert-${task.id.value}", approval = findApproval(state))
        finishRevert(task, commit, revert.url, revert.failure)
    }

    // 사람이 병합한다고 답해 병합했으면 그 질문.
    private fun findApproval(state: AutoMergeState): Inquiry? =
        state.inquiryId?.let { inquiryRepository.find(it) }?.takeIf { it.answer?.let(MergeDecision::of) == MergeDecision.MERGE }

    // 다시 하면 될 수 있는 실패는 예외로 둔다. 나머지는 이유를 돌려준다. push할 때마다 CI가 돌 수 있어 되풀이하지 않는다.
    private fun revert(task: Task, commit: String, branch: String, approval: Inquiry?): Revert {
        // 연 뒤 저장하기 전에 서버가 멈췄으면 이미 있다.
        pullRequests.find(task.repository, branch)?.let { return Revert(url = it) }
        val number: Int = checkNotNull(pullRequestRepository.find(task.id)).number
        val issueTitle: String? = issueTitles.find(task)
        return try {
            if (isRecovered(task, commit)) return Revert(failure = AutoMergeState.BASE_RECOVERED)
            when (val pushed: RevertPush = revertBranches.push(task.repository, task.baseBranch, commit, branch, pullRequestWriter.revertMessage(task, issueTitle, number, commit))) {
                RevertPush.Pushed -> Revert(url = pullRequests.open(task.repository, branch, task.baseBranch, pullRequestWriter.revertTitle(task, issueTitle, number), pullRequestWriter.revertBody(task, number, commit, approval)))
                is RevertPush.Failed -> Revert(failure = pushed.reason)
            }
        } catch (e: GitHubUnavailableException) {
            throw e
        } catch (e: TaskPreparationException) {
            // 예: 기준 branch가 없어졌다.
            Revert(failure = e.reason)
        } catch (e: PullRequestRejectedException) {
            // 답을 받지 못한 앞의 요청이 방금 처리됐을 수 있다.
            pullRequests.find(task.repository, branch)?.let { Revert(url = it) } ?: Revert(failure = "GitHub가 PR을 거절했습니다(${e.reason}).")
        } catch (e: IllegalStateException) {
            // 예: App에 권한이 없다.
            log.warn("되돌리는 PR을 열지 못했다: task={}", task.id.value, e)
            Revert(failure = "오류가 발생해 롤백 PR을 생성하지 못했습니다. 자세한 원인은 서버 로그에서 확인할 수 있습니다.")
        }
    }

    // 연 PR의 주소나 열지 않은 이유.
    private class Revert(val url: String? = null, val failure: String? = null)

    // 프로젝트를 멈췄거나 서버가 꺼져 있던 사이에 사람이 고쳤거나 CI를 다시 돌렸을 수 있다. 고친 것까지 되돌리지 않는다.
    private fun isRecovered(task: Task, commit: String): Boolean = ciRuns.findRecovered(task.repository, task.baseBranch, setOf(commit)).isNotEmpty()

    private fun finishRevert(task: Task, commit: String, url: String?, failure: String?) = transactionTemplate.executeWithoutResult {
        // 가장 먼저 잠근다. 다른 것을 먼저 읽으면 기다리는 사이에 사람이 저장한 규칙을 보지 못하고 옛것으로 덮는다.
        projectRepository.lock(checkNotNull(task.projectId))
        val number: Int = checkNotNull(pullRequestRepository.find(task.id)).number
        if (url != null) addRevertToReason(checkNotNull(task.projectId), url)
        autoMergeRepository.saveRevert(task.id, url, failure?.take(MAX_REASON_LENGTH))
        // 풀렸다고 적는 것은 BaseCiWatcher가 한다. 바로 다음에 보게 한다.
        if (failure == AutoMergeState.BASE_RECOVERED) baseCiRepository.markChecked(task.id, Instant.now(clock))
        replyRepository.append(Reply.of(task.repository, number, pullRequestWriter.mergeFailed(commit, url, failure), Instant.now(clock)))
    }

    // 화면은 멈춘 이유를 그대로 보여 준다. 무엇을 병합하면 되는지 바로 알게 한다. 그사이 사람이 다시 켰거나 다른 이유로 멈췄으면 그대로 둔다. 잇달아 병합한 것이 함께 실패하면 PR이 여럿이다.
    private fun addRevertToReason(projectId: ProjectId, url: String) {
        val policy: AutoMergePolicy = autoMergeRepository.findPolicy(projectId)
        val reason: String = policy.haltedReason?.takeIf { HALTED in it } ?: return
        val added: String = reason + (if (REVERTS in reason) ", " else REVERTS) + "#${url.substringAfterLast('/')}"
        if (added.length <= MAX_REASON_LENGTH) autoMergeRepository.savePolicy(projectId, policy.copy(haltedReason = added), Instant.now(clock))
    }

    private fun haltReason(number: Int): String = "PR #$number $HALTED"

    companion object {
        private const val BATCH = 50
        private const val HALTED = "병합 후 기준 브랜치의 CI가 실패했습니다. 문제를 수정하거나 롤백한 뒤 다시 켜 주세요."
        private const val OUTSIDE_HALTED = " 외부 PR은 판정만 진행합니다. 다시 병합하게 하려면 '외부 PR'에서 '판정하고 병합'을 선택해 주세요."
        private const val REVERTS = " 롤백 PR: "
        private val RETRY_DELAY: Duration = Duration.ofMinutes(10)
        private val RETRY_LIMIT: Duration = Duration.ofDays(1)
        private const val MAX_REASON_LENGTH = 500
    }
}
