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

// 규칙(AutoMergePolicy)에 맞는 PR을 병합까지 한 걸음씩 옮긴다. PullRequestTracker가 PR을 볼 때마다 부르고, 한 번에 한 걸음만 한다.
// 차례: CI 통과 -> 바뀐 파일의 규칙 -> 기준 branch 합치기 -> (다시 CI) -> 별도 에이전트의 리뷰 -> (고칠 것이 있으면 한 번 고치고 처음부터) -> 병합. 어디서든 규칙에 어긋나면 이유와 함께 사람에게 넘긴다.
// 리뷰와 CI는 지금의 마지막 commit에서 통과한 것만 친다. 병합해도 되는지는 AutoMergeJudge가 보고, 여기서는 합치기, 리뷰, 병합을 시키고 진행을 저장한다.
@Component
@ConditionalOnWorker
class AutoMerger(
    private val autoMergeJudge: AutoMergeJudge,
    private val autoMergeRepository: AutoMergeRepository,
    private val autoMergeLock: AutoMergeLock,
    private val pullRequestRepository: PullRequestRepository,
    private val pullRequests: PullRequests,
    private val pullRequestWriter: PullRequestWriter,
    private val findingsReporter: FindingsReporter,
    private val taskRepository: TaskRepository,
    private val taskReader: TaskReader,
    private val taskFixReader: TaskFixReader,
    private val fixStarter: FixStarter,
    private val projectGate: ProjectGate,
    private val goalGate: GoalGate,
    private val replyRepository: ReplyRepository,
    private val transactionTemplate: TransactionTemplate,
    private val clock: Clock,
) {
    private val log: Logger = LoggerFactory.getLogger(javaClass)

    // now는 방금 GitHub에서 읽은 열린 PR이고, 그 CI까지 저장한 뒤에 부른다. 설정 파일로 등록한 저장소에는 규칙이 없어 아무것도 하지 않는다.
    fun advance(id: TaskId, now: PullRequestSnapshot) {
        val task: Task = taskReader.read(id)
        val projectId: ProjectId = task.projectId ?: return
        val policy: AutoMergePolicy = autoMergeRepository.findPolicy(projectId)
        // 고치거나 리뷰하는 중이면 끝난 뒤에 본다. 실패했거나 취소한 작업은 사람의 차례다.
        if (!policy.enabled || task.status != TaskStatus.PR_OPENED) return
        val last: AutoMergeState? = autoMergeRepository.find(id)
        // Goal을 시작하며 켠 규칙은 사람이 보려고 둔 다른 PR을 병합하지 않는다. 이미 병합하려던 것이면 아래에서 사람에게 넘긴다.
        if (policy.goalOnly && task.goalId == null && last?.status !in TRYING) return
        // 병합했지만 GitHub가 아직 열린 PR이라고 답했다.
        if (last?.status == AutoMergeStatus.MERGED) return
        if (last != null && isUnchanged(last, now, policy)) return
        val candidate = MergeCandidate(task, projectId, checkNotNull(pullRequestRepository.find(id)), now, policy, last)
        when (val obstacle: MergeObstacle? = advance(candidate)) {
            is MergeObstacle.Hold -> if (!isMergeSent(candidate)) hold(candidate, obstacle)
            is MergeObstacle.Wait -> if (!isMergeSent(candidate)) transactionTemplate.executeWithoutResult {
                save(candidate, if (obstacle.first) AutoMergeStatus.ACTIVE else AutoMergeStatus.WAITING, obstacle.reason)
                // 넘긴다고 적지 않고 사람을 기다린다. 지적한 것이 남아 있으면 그것만은 알린다.
                if (obstacle.reason == AutoMergeJudge.CI_FAILED) findingsReporter.append(task, candidate.number, body = null)
            }
            null -> {}
        }
    }

    // PR이 병합된 것을 알아챘다. 병합을 시키고 답을 받지 못했던 것이면 서버가 병합한 것으로 적는다.
    // 시킨 commit이 아니거나 시킨 지 오래된 뒤에 병합됐으면 사람이 한 것이다. 서버의 것으로 적으면 사람이 병합한 것을 되돌리려 한다.
    fun confirmMerged(id: TaskId, now: PullRequestSnapshot) {
        val state: AutoMergeState = autoMergeRepository.find(id)?.takeIf { it.status == AutoMergeStatus.MERGING && it.headCommit == now.headCommit } ?: return
        if (now.endedAt?.isAfter(state.updatedAt.plus(MERGE_FORGOTTEN)) == true) return
        finish(taskReader.read(id), checkNotNull(pullRequestRepository.find(id)).number, state, now.mergeCommit)
    }

    // 병합을 시키고 답을 받지 못했다. 늦게 끝날 수 있어, 어떤 까닭이든 넘기거나 기다리는 것으로 바꾸기 전에 처음 시킨 때부터 잠시 기다린다. 다시 시켜 거절당한 것도 앞의 것이 병합하는 중이어서일 수 있다.
    // 바꾼 뒤에 병합되면 서버가 한 것으로 적지 않아(confirmMerged) 그 뒤의 CI가 실패해도 되돌리지 않는다. commit이 바뀌었으면 시킨 것은 병합되지 않는다.
    private fun isMergeSent(candidate: MergeCandidate): Boolean = candidate.mergeSince?.isAfter(Instant.now(clock).minus(MERGE_LIMIT)) == true

    // 넘긴 PR은 무언가 바뀌었을 때만 다시 본다. PR의 updated_at이 바뀌지 않는 것도 있어 가끔은 그냥 본다.
    private fun isUnchanged(last: AutoMergeState, now: PullRequestSnapshot, policy: AutoMergePolicy): Boolean =
        last.status == AutoMergeStatus.HELD && last.headCommit == now.headCommit && last.policyVersion == policy.version &&
            !now.updatedAt.isAfter(last.updatedAt) && last.updatedAt.isAfter(Instant.now(clock).minus(LOOK_ANYWAY))

    // 한 걸음을 뗀다. 상태를 이미 저장했거나 바꿀 것이 없으면 null이다. 값싼 것부터 본다. GitHub를 더 부르거나 AI를 쓰는 것은 뒤에 둔다.
    private fun advance(candidate: MergeCandidate): MergeObstacle? {
        autoMergeJudge.findProblem(candidate)?.let { return it }
        val fixes: List<TaskFix> = taskFixReader.findAll(candidate.task.id)
        val review: TaskFix? = autoMergeJudge.findReview(candidate, fixes)
        autoMergeJudge.findReviewProblem(candidate, review, fixes)?.let { return it }
        // 서로 기준 branch를 바꿔 다시 돌게 하지 않도록 프로젝트마다 하나씩 한다.
        if (autoMergeRepository.hasOtherActive(candidate.projectId, candidate.task.id)) return MergeObstacle.Wait("앞의 PR이 병합되기를 기다립니다.", first = false)
        autoMergeJudge.findContentProblem(candidate, fixes)?.let { return it }
        // 고치면 commit이 바뀌므로 기준 branch를 합치기 전에 한다.
        if (review?.result == FixResult.RETURNED) return startFix(candidate, review)
        val base: BaseComparison = autoMergeJudge.compareToBase(candidate)
        // 시킨 병합이 끝나는 중일 수 있다. commit을 바꾸거나 새로 리뷰하지 않는다.
        if ((base.behind > 0 || review == null) && isMergeSent(candidate)) return null
        if (base.behind > 0) return updateBranch(candidate)
        autoMergeJudge.findBaseProblem(candidate, base)?.let { return it }
        return if (review == null) startReview(candidate, fixes) else merge(candidate, review)
    }

    // 따로 통과한 PR 둘을 합치면 깨질 수 있다. 합친 commit에서 CI와 리뷰를 다시 한다.
    private fun updateBranch(candidate: MergeCandidate): MergeObstacle? = with(candidate) {
        if (!projectGate.isWritable(repository)) return null
        // GitHub는 부탁을 받은 뒤에 합치고, 하지 못해도 알려 주지 않는다. 자리를 쥔 채 끝없이 기다리지 않는다.
        if (last?.status == AutoMergeStatus.ACTIVE && last.headCommit == head && last.reason == UPDATING) {
            return if (last.updatedAt.isBefore(Instant.now(clock).minus(UPDATE_LIMIT))) MergeObstacle.Hold("GitHub에 기준 브랜치를 합치게 했지만 합쳐지지 않았습니다. PR에서 직접 합칩니다.") else null
        }
        val isWaitingForConflict: Boolean = last?.status == AutoMergeStatus.ACTIVE && last.headCommit == head && last.reason == CONFLICTING
        if (isWaitingForConflict && !checkNotNull(last).updatedAt.isBefore(Instant.now(clock).minus(UPDATE_LIMIT))) return null
        val refused: String = pullRequests.updateBranch(repository, number, head) ?: return MergeObstacle.Wait(UPDATING, first = true)
        // 앞에서 합치게 한 것이 늦게 끝났거나 사람이 commit을 더했다.
        if (pullRequests.read(repository, number).headCommit != head) return null
        val refusal = MergeObstacle.Hold("기준 브랜치를 합치지 못했습니다($refused).")
        // 앞의 PR을 막 병합해 GitHub가 이 PR에 충돌을 아직 적지 않았다. 적으면 Goal의 PR은 서버가 풀고(ConflictFixStarter), 다른 PR은 사람에게 넘긴다(AutoMergeJudge).
        // 기다려도 적지 않아 넘긴 commit이면 다시 기다리지 않는다. 볼 때마다 자리를 쥐어 다른 PR이 늦어진다.
        val mayWait: Boolean = CONFLICT in refused && !isWaitingForConflict && last?.notified != noticeOf(head, refusal)
        return if (mayWait) MergeObstacle.Wait(CONFLICTING, first = true) else refusal
    }

    private fun startReview(candidate: MergeCandidate, fixes: List<TaskFix>): MergeObstacle = with(candidate) {
        val reviewer: String = checkNotNull(policy.reviewer)
        autoMergeJudge.findReviewerProblem(this, fixes)?.let { return it }
        // 시작하지 못했는데 자리를 쥐면, 그 다른 작업이 기다리는 PR까지 막아 아무것도 움직이지 않을 수 있다.
        if (!fixStarter.start(task, head, FixCause.MergeReview(reviewer))) return MergeObstacle.Wait("같은 이슈의 다른 작업이 끝나면 리뷰합니다.", first = false)
        return MergeObstacle.Wait("$reviewer 에이전트가 리뷰합니다.", first = true)
    }

    private fun startFix(candidate: MergeCandidate, review: TaskFix): MergeObstacle = with(candidate) {
        autoMergeJudge.findFixProblem(this)?.let { return it }
        if (!fixStarter.start(task, head, FixCause.Findings(review.report.orEmpty()))) return MergeObstacle.Wait("같은 이슈의 다른 작업이 끝나면 리뷰에서 지적받은 것을 고칩니다.", first = false)
        return MergeObstacle.Wait("리뷰에서 지적받은 것을 고칩니다.", first = true)
    }

    private fun merge(candidate: MergeCandidate, review: TaskFix): MergeObstacle? = with(candidate) {
        autoMergeLock.locking {
            // GitHub를 읽는 사이에 규칙을 바꾸거나 끄거나 프로젝트나 Goal을 멈췄을 수 있다. 작업, 프로젝트, Goal의 차례로 잠그고 다시 본다.
            val merging: Boolean = checkNotNull(
                transactionTemplate.execute {
                    val isOpened: Boolean = taskRepository.lock(task.id)?.status == TaskStatus.PR_OPENED
                    val isReady: Boolean = isOpened && projectGate.lockReady(repository) && (task.goalId == null || goalGate.lockStop(task.goalId) == null)
                    val current: AutoMergePolicy = autoMergeRepository.findPolicy(projectId)
                    val ready: Boolean = isReady && current.enabled && current.version == policy.version
                    if (ready) save(this, AutoMergeStatus.MERGING, "병합하고 있습니다.")
                    ready
                },
            )
            if (!merging) return@locking null
            val reviewer: String = checkNotNull(policy.reviewer)
            val result: MergeResult = try {
                pullRequests.merge(repository, number, head, policy.method, pullRequestWriter.mergeTitle(task, number), pullRequestWriter.mergeMessage(task, reviewer))
            } catch (e: GitHubUnavailableException) {
                // 시킬 때마다 답이 없다. 차례를 쥔 채 끝없이 되풀이하면 이 프로젝트의 다른 PR이 모두 기다린다. 넘긴 뒤에도 가끔 다시 본다.
                if (sentSince(this)?.isBefore(Instant.now(clock).minus(MERGE_GIVE_UP)) != true) throw e
                return@locking MergeObstacle.Hold("GitHub에 병합을 거듭 시켰지만 답을 받지 못했습니다.")
            }
            when (result) {
                is MergeResult.Merged -> {
                    log.info("PR을 병합했다: task={}, pr={}, commit={}", task.id.value, number, result.commit)
                    finish(task, number, checkNotNull(autoMergeRepository.find(task.id)), result.commit)
                    null
                }
                MergeResult.Moved -> MergeObstacle.Wait("그사이 PR이나 기준 브랜치가 바뀌어 다시 봅니다.", first = true)
                is MergeResult.Refused -> MergeObstacle.Hold("GitHub가 병합을 거절했습니다(${result.reason}).")
            }
        }
    }

    // PR이 병합된 것은 다음에 PR을 읽을 때 저장한다(PullRequestTracker). 이 작업을 기다리던 작업은 그때 시작한다.
    private fun finish(task: Task, number: Int, state: AutoMergeState, mergeCommit: String?) {
        val now: Instant = Instant.now(clock)
        val fixes: List<TaskFix> = taskFixReader.findAll(task.id)
        val isFixed: Boolean = fixes.any { it.cause is FixCause.Findings && it.result == FixResult.PUSHED }
        val review: TaskFix? = fixes.lastOrNull { it.cause is FixCause.MergeReview && it.result == FixResult.APPROVED }
        transactionTemplate.executeWithoutResult {
            autoMergeRepository.save(state.copy(status = AutoMergeStatus.MERGED, reason = null, mergeCommit = mergeCommit, updatedAt = now, after = AfterMerge.WATCHING.takeIf { mergeCommit != null }))
            replyRepository.append(Reply.of(task.repository, number, pullRequestWriter.merged((review?.cause as? FixCause.MergeReview)?.reviewer.orEmpty(), review?.report, isFixed), now))
        }
    }

    private fun hold(candidate: MergeCandidate, obstacle: MergeObstacle.Hold) = with(candidate) {
        val notice: String = noticeOf(head, obstacle)
        if (last?.status != AutoMergeStatus.HELD || last.reason != obstacle.reason) log.info("PR을 사람에게 넘긴다: task={}, pr={}, {}", task.id.value, number, obstacle.reason)
        transactionTemplate.executeWithoutResult {
            save(this, AutoMergeStatus.HELD, obstacle.reason, notice)
            if (last?.notified != notice) findingsReporter.hold(task, number, obstacle)
        }
    }

    // 지금 다시 시키는 병합을 처음 시킨 때. 그사이 규칙을 저장했거나, 서버가 멈춰 있었거나, 충돌을 푸느라 오래 시키지 않았으면 새로 시키는 것이라 없다.
    private fun sentSince(candidate: MergeCandidate): Instant? = with(candidate) { mergeSince?.takeIf { last?.policyVersion == policy.version && it.isAfter(Instant.now(clock).minus(MERGE_FORGOTTEN)) } }

    private fun noticeOf(head: String, obstacle: MergeObstacle.Hold): String = "$head ${obstacle.reason}".take(MAX_NOTICE_LENGTH)

    private fun save(candidate: MergeCandidate, status: AutoMergeStatus, reason: String, notified: String? = candidate.last?.notified) = with(candidate) {
        val now: Instant = Instant.now(clock)
        // 병합은 답을 받을 때까지 다시 시킨다. 처음 시킨 때를 지켜야 넘기기를 기다리는 것이 끝난다.
        val updatedAt: Instant = sentSince(this).takeIf { status == AutoMergeStatus.MERGING } ?: now
        autoMergeRepository.save(AutoMergeState(task.id, status, head, headSince ?: now, reason.take(MAX_REASON_LENGTH), notified, policy.version, mergeCommit = null, updatedAt))
    }

    companion object {
        private val TRYING: Set<AutoMergeStatus?> = setOf(AutoMergeStatus.ACTIVE, AutoMergeStatus.WAITING, AutoMergeStatus.MERGING)
        private val MERGE_LIMIT: Duration = Duration.ofMinutes(5)

        // 이만큼 거듭 시켜도 답이 없으면 넘긴다. MERGE_FORGOTTEN보다 짧아야 넘길 수 있다.
        private val MERGE_GIVE_UP: Duration = Duration.ofMinutes(30)

        // 처음 시킨 지 이만큼 지난 병합은 끝난 일로 본다.
        private val MERGE_FORGOTTEN: Duration = Duration.ofHours(1)
        private val LOOK_ANYWAY: Duration = Duration.ofMinutes(10)

        private const val UPDATING = "GitHub가 기준 브랜치를 합치고 있습니다. 합친 뒤 CI를 다시 기다립니다."
        private const val CONFLICTING = "기준 브랜치와 충돌합니다. GitHub가 PR에 충돌을 적기를 기다립니다."
        private val UPDATE_LIMIT: Duration = Duration.ofMinutes(10)

        // GitHub가 기준 branch를 합치지 않은 이유. 예: merge conflict between base and head
        private const val CONFLICT = "merge conflict"

        private const val MAX_REASON_LENGTH = 500
        private const val MAX_NOTICE_LENGTH = 600
    }
}
