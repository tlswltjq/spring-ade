package com.ade.domain

import com.ade.ConditionalOnWorker
import com.ade.storage.AutoMergeRepository
import com.ade.storage.PullRequestRepository
import com.ade.storage.ReplyRepository
import com.ade.storage.TaskRepository
import java.time.Clock
import java.time.Duration
import java.time.Instant
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Component
import org.springframework.transaction.support.TransactionTemplate

// GitHub에 기준 branch 합치기와 병합을 시키고 그 진행을 저장한다. 답을 받지 못한 병합도 이어 본다.
// 병합해도 되는지는 보지 않는다. ADE가 연 PR은 AutoMerger가, 밖에서 연 PR은 OutsidePullRequestReviewer가 정한 뒤에 부른다.
@Component
@ConditionalOnWorker
class MergeSender(
    private val properties: com.ade.AdeProperties,
    private val autoMergeRepository: AutoMergeRepository,
    private val autoMergeLock: AutoMergeLock,
    private val pullRequestRepository: PullRequestRepository,
    private val pullRequests: PullRequests,
    private val pullRequestWriter: PullRequestWriter,
    private val issueTitles: IssueTitles,
    private val taskRepository: TaskRepository,
    private val taskReader: TaskReader,
    private val taskFixReader: TaskFixReader,
    private val projectGate: ProjectGate,
    private val goalGate: GoalGate,
    private val replyRepository: ReplyRepository,
    private val inquiryDesk: InquiryDesk,
    private val transactionTemplate: TransactionTemplate,
    private val clock: Clock,
) {
    private val log: Logger = LoggerFactory.getLogger(javaClass)

    // PR이 병합된 것을 알아챘다. 병합을 시키고 답을 받지 못했던 것이면 서버가 병합한 것으로 적는다.
    // 시킨 commit이 아니거나 시킨 지 오래된 뒤에 병합됐으면 사람이 한 것이다. 서버의 것으로 적으면 사람이 병합한 것을 되돌리려 한다.
    fun confirmMerged(id: TaskId, now: PullRequestSnapshot) {
        val state: AutoMergeState = autoMergeRepository.find(id)?.takeIf { it.status == AutoMergeStatus.MERGING && it.headCommit == now.headCommit } ?: return
        if (now.endedAt?.isAfter(state.updatedAt.plus(MERGE_FORGOTTEN)) == true) return
        // 병합을 요청한 뒤에 온 승인은 이 병합의 근거가 아니다.
        val approval: Inquiry? = state.inquiryId?.let { inquiryDesk.read(it) }?.takeIf { it.answer?.let { answer -> answer.answeredAt.isBefore(state.updatedAt) && MergeDecision.of(answer) == MergeDecision.MERGE } == true }
        finish(taskReader.read(id), checkNotNull(pullRequestRepository.find(id)).number, state, now.mergeCommit, approval)
    }

    // 병합을 시키고 답을 받지 못했다. 늦게 끝날 수 있어, 어떤 까닭이든 넘기거나 기다리는 것으로 바꾸기 전에 처음 시킨 때부터 잠시 기다린다. 다시 시켜 거절당한 것도 앞의 것이 병합하는 중이어서일 수 있다.
    // 바꾼 뒤에 병합되면 서버가 한 것으로 적지 않아(confirmMerged) 그 뒤의 CI가 실패해도 되돌리지 않는다. commit이 바뀌었으면 시킨 것은 병합되지 않는다.
    fun isSent(candidate: MergeCandidate): Boolean = candidate.mergeSince?.isAfter(Instant.now(clock).minus(MERGE_LIMIT)) == true

    // 따로 통과한 PR 둘을 합치면 깨질 수 있다. 합친 commit에서 CI를 다시 한다. 상태를 이미 저장했거나 바꿀 것이 없으면 null이다.
    fun updateBranch(candidate: MergeCandidate): MergeObstacle? = with(candidate) {
        if (!projectGate.isWritable(repository)) return null
        // GitHub는 부탁을 받은 뒤에 합치고, 하지 못해도 알려 주지 않는다. 자리를 쥔 채 끝없이 기다리지 않는다.
        if (last?.status == AutoMergeStatus.ACTIVE && last.headCommit == head && last.reason == UPDATING) {
            return if (last.updatedAt.isBefore(Instant.now(clock).minus(UPDATE_LIMIT))) MergeObstacle.Hold("GitHub에 기준 브랜치 병합을 요청했지만 완료되지 않았습니다. PR에서 직접 병합해 주세요.") else null
        }
        val isWaitingForConflict: Boolean = last?.status == AutoMergeStatus.ACTIVE && last.headCommit == head && last.reason == CONFLICTING
        if (isWaitingForConflict && !checkNotNull(last).updatedAt.isBefore(Instant.now(clock).minus(UPDATE_LIMIT))) return null
        val refused: String = pullRequests.updateBranch(repository, number, head) ?: return MergeObstacle.Wait(UPDATING, first = true)
        // 앞에서 합치게 한 것이 늦게 끝났거나 사람이 commit을 더했다.
        if (pullRequests.read(repository, number).headCommit != head) return null
        val refusal = MergeObstacle.Hold("기준 브랜치를 PR에 병합하지 못했습니다($refused).")
        // 앞의 PR을 막 병합해 GitHub가 이 PR에 충돌을 아직 적지 않았다. 적으면 Goal의 PR은 서버가 풀고(ConflictFixStarter), 다른 PR은 사람에게 넘긴다(AutoMergeJudge).
        // 기다려도 적지 않아 넘긴 commit이면 다시 기다리지 않는다. 볼 때마다 자리를 쥐어 다른 PR이 늦어진다.
        val mayWait: Boolean = CONFLICT in refused && !isWaitingForConflict && last?.notified != noticeOf(this, refusal)
        return if (mayWait) MergeObstacle.Wait(CONFLICTING, first = true) else refusal
    }

    // isAllowed는 병합을 시키기 바로 전에 다시 읽은 규칙으로도 병합해도 되는지다. message는 병합 commit에 남길 말이다. approval은 사용자가 병합을 승인한 질문이다. 자동 병합이면 없다.
    fun merge(candidate: MergeCandidate, message: String, approval: Inquiry? = null, verifyGate: (() -> Boolean)? = null, isAllowed: (AutoMergePolicy) -> Boolean): MergeObstacle? = with(candidate) {
        // 시킨 병합의 답이 오래 없다. 차례를 쥔 채 끝없이 되풀이하면 이 프로젝트의 다른 PR이 모두 기다린다. 넘긴 뒤에도 가끔 다시 본다.
        // 시키기 전에 본다. 시킨 뒤에 넘기면 그 병합이 됐을 때 서버가 한 것으로 적지 못한다.
        if (sentSince(this)?.isBefore(Instant.now(clock).minus(MERGE_GIVE_UP)) == true) return MergeObstacle.Hold("GitHub에 병합을 요청했지만 오랫동안 응답을 받지 못했습니다.")
        // GitHub는 병합할 때 commit만 견준다. 그사이 PR을 다른 branch로 돌렸으면 엉뚱한 곳에 병합된다.
        if (pullRequests.read(repository, number).let { it.baseBranch != now.baseBranch || it.headCommit != head }) return MergeObstacle.Wait(MOVED, first = true)
        autoMergeLock.locking {
            val strict = properties.reviewGates.any { it.project == projectId.value && it.mode == GateMode.ENFORCE }
            if (strict && verifyGate?.invoke() != true) return@locking MergeObstacle.Wait("최신 필수 검사를 확인해야 합니다.", first = false)
            // GitHub를 읽는 사이에 규칙을 바꾸거나 끄거나 프로젝트나 Goal을 멈췄을 수 있다. 작업, 프로젝트, Goal의 차례로 잠그고 다시 본다.
            val merging: Boolean = checkNotNull(
                transactionTemplate.execute {
                    // 고치거나 리뷰하지 못했거나 취소한 뒤에도 사람이 지금의 코드를 병합하라고 할 수 있다. 밖에서 연 PR은 다시 시켜 통과했을 수도 있다.
                    val locked = taskRepository.lock(task.id)
                    if (strict && (locked?.fixNumber != task.fixNumber || locked.status != TaskStatus.PR_OPENED)) return@execute false
                    val isOpened: Boolean = locked?.status?.let { it == TaskStatus.PR_OPENED || ((task.kind == TaskKind.REVIEW || approval != null) && (it == TaskStatus.CANCELED || it == TaskStatus.FAILED)) } == true
                    val isReady: Boolean = isOpened && projectGate.lockReady(repository) && (task.goalId == null || goalGate.lockStop(task.goalId) == null)
                    // 승인 요청이 대기 중인 채로 자동 병합할 때, 그사이 응답이 왔으면 병합하지 않고 다음에 그 응답을 먼저 처리한다.
                    val isUnanswered: Boolean = question?.isOpen != true || inquiryDesk.isStillOpen(question)
                    val ready: Boolean = isReady && isUnanswered && isAllowed(autoMergeRepository.findPolicy(projectId))
                    if (ready) save(this, AutoMergeStatus.MERGING, "병합하고 있습니다.")
                    ready
                },
            )
            if (!merging) return@locking null
            when (val result: MergeResult = pullRequests.merge(repository, number, head, policy.method, pullRequestWriter.mergeTitle(task, issueTitles.find(task), number), message)) {
                is MergeResult.Merged -> {
                    log.info("PR을 병합했다: task={}, pr={}, commit={}", task.id.value, number, result.commit)
                    finish(task, number, checkNotNull(autoMergeRepository.find(task.id)), result.commit, approval)
                    null
                }
                MergeResult.Moved -> MergeObstacle.Wait(MOVED, first = true)
                is MergeResult.Refused -> MergeObstacle.Hold("GitHub가 병합을 거절했습니다(${result.reason}).")
            }
        }
    }

    // PR이 병합된 것은 다음에 PR을 읽을 때 저장한다(PullRequestTracker). 이 작업을 기다리던 작업은 그때 시작한다.
    private fun finish(task: Task, number: Int, state: AutoMergeState, mergeCommit: String?, approval: Inquiry?) {
        val now: Instant = Instant.now(clock)
        transactionTemplate.executeWithoutResult {
            // 병합이 끝나 대기 중인 승인 요청은 취소한다. 그전에 온 응답이어도 이 병합의 근거가 아니면 적지 않는다. 화면에서 응답할 때(InquiryDesk.answer)처럼 작업을 먼저 잠근다.
            if (task.kind == TaskKind.REVIEW) {
                taskRepository.lock(task.id)
                inquiryDesk.withdraw(InquirySubject.OfTask(task.id))
            }
            autoMergeRepository.save(state.copy(status = AutoMergeStatus.MERGED, reason = null, mergeCommit = mergeCommit, updatedAt = now, after = AfterMerge.WATCHING.takeIf { mergeCommit != null }, inquiryId = approval?.id))
            // 밖에서 연 PR에는 왜 병합하는지 판정할 때 이미 적었다. 병합한 것은 GitHub가 PR에 보여 준다.
            if (task.kind != TaskKind.REVIEW) replyRepository.append(Reply.of(task.repository, number, describe(task, approval), now))
        }
    }

    private fun describe(task: Task, approval: Inquiry?): String {
        val fixes: List<TaskFix> = taskFixReader.findAll(task.id)
        val isFixed: Boolean = fixes.any { it.cause is FixCause.Findings && it.result == FixResult.PUSHED }
        val review: TaskFix? = fixes.lastOrNull { it.cause is FixCause.MergeReview && it.result == FixResult.APPROVED }
        return pullRequestWriter.merged(review, isFixed, approval)
    }

    // 지금 다시 시키는 병합을 처음 시킨 때. 그사이 규칙을 저장했거나, 서버가 멈춰 있었거나, 충돌을 푸느라 오래 시키지 않았으면 새로 시키는 것이라 없다.
    private fun sentSince(candidate: MergeCandidate): Instant? = with(candidate) { mergeSince?.takeIf { last?.policyVersion == policy.version && it.isAfter(Instant.now(clock).minus(MERGE_FORGOTTEN)) } }

    // Approve로 풀 수 없는 것을 넘기며 PR에 알렸는지 가리는 값.
    fun noticeOf(candidate: MergeCandidate, obstacle: MergeObstacle.Hold): String = AutoMergeState.noticeOf(candidate.head, approver = null, unused = null, obstacle.reason)

    fun save(candidate: MergeCandidate, status: AutoMergeStatus, reason: String, notified: String? = candidate.last?.notified, inquiryId: InquiryId? = candidate.question?.id) = with(candidate) {
        val now: Instant = Instant.now(clock)
        // 병합은 답을 받을 때까지 다시 시킨다. 처음 시킨 때를 지켜야 넘기기를 기다리는 것이 끝난다. 그사이 사용자가 승인했으면 그 승인으로 새로 시키는 것이다.
        val updatedAt: Instant = sentSince(this)?.takeIf { status == AutoMergeStatus.MERGING && question?.answer?.answeredAt?.isAfter(it) != true } ?: now
        autoMergeRepository.save(
            AutoMergeState(task.id, status, head, headSince ?: now, reason.cutTo(MAX_REASON_LENGTH), notified, policy.version, mergeCommit = null, updatedAt, earlierHeads = earlierHeads, inquiryId = inquiryId),
        )
    }

    companion object {
        private val MERGE_LIMIT: Duration = Duration.ofMinutes(5)

        // 이만큼 거듭 시켜도 답이 없으면 넘긴다. MERGE_FORGOTTEN보다 짧아야 넘길 수 있다.
        private val MERGE_GIVE_UP: Duration = Duration.ofMinutes(30)

        // 처음 시킨 지 이만큼 지난 병합은 끝난 일로 본다. AutoMergeRepository.hasOtherActive와 같아야 한다.
        private val MERGE_FORGOTTEN: Duration = Duration.ofHours(1)

        private const val MOVED = "PR이나 기준 브랜치가 변경되어 다시 확인합니다."
        private const val UPDATING = "기준 브랜치를 PR에 병합하고 있습니다. 완료되면 CI 결과를 다시 기다립니다."
        private const val CONFLICTING = "기준 브랜치와 충돌합니다. GitHub의 충돌 상태가 업데이트되기를 기다립니다."
        private val UPDATE_LIMIT: Duration = Duration.ofMinutes(10)

        // GitHub가 기준 branch를 합치지 않은 이유. 예: merge conflict between base and head
        private const val CONFLICT = "merge conflict"

        private const val MAX_REASON_LENGTH = 500
    }
}
