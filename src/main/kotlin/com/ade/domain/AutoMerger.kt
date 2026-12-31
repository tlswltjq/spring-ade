package com.ade.domain

import com.ade.ConditionalOnWorker
import com.ade.storage.AutoMergeRepository
import com.ade.storage.PullRequestRepository
import java.time.Clock
import java.time.Duration
import java.time.Instant
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Component
import org.springframework.transaction.support.TransactionTemplate

// ADE가 연 PR을 리뷰하고, 규칙(AutoMergePolicy)에 맞으면 병합까지 한 걸음씩 옮긴다. PullRequestTracker가 PR을 볼 때마다 부르고, 한 번에 한 걸음만 한다.
// 차례: CI 통과 -> 기준 branch 합치기 -> (다시 CI) -> 별도 에이전트의 리뷰 -> (고칠 것이 있으면 한 번 고치고 처음부터) -> (크기 같은 규칙에 걸렸으면 깊은 리뷰) -> 병합.
// 판정만 하거나 규칙에 어긋나 사람이 병합할 PR도 리뷰는 한다. 기준 branch를 합치거나 차례를 기다리지 않고 리뷰한 뒤, 판정과 이유를 적어 넘긴다.
// 리뷰와 CI는 지금의 마지막 commit에서 통과한 것만 친다. 병합해도 되는지는 AutoMergeJudge가 보고, 합치기와 병합을 시키는 것은 MergeSender가 한다. 여기서는 차례를 정하고 리뷰와 고치기를 시킨다.
@Component
@ConditionalOnWorker
class AutoMerger(
    private val autoMergeJudge: AutoMergeJudge,
    private val mergeSender: MergeSender,
    private val autoMergeRepository: AutoMergeRepository,
    private val pullRequestRepository: PullRequestRepository,
    private val pullRequestWriter: PullRequestWriter,
    private val findingsReporter: FindingsReporter,
    private val taskReader: TaskReader,
    private val taskFixReader: TaskFixReader,
    private val fixStarter: FixStarter,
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
        if (policy.mode == ReviewMode.OFF || task.status != TaskStatus.PR_OPENED) return
        val last: AutoMergeState? = autoMergeRepository.find(id)
        // 병합했지만 GitHub가 아직 열린 PR이라고 답했다.
        if (last?.status == AutoMergeStatus.MERGED) return
        if (last != null && isUnchanged(last, now, policy)) return
        val candidate = MergeCandidate(task, projectId, checkNotNull(pullRequestRepository.find(id)), now, policy, last)
        when (val obstacle: MergeObstacle? = advance(candidate)) {
            is MergeObstacle.Hold -> if (!mergeSender.isSent(candidate)) hold(candidate, obstacle)
            is MergeObstacle.Wait -> if (!mergeSender.isSent(candidate)) transactionTemplate.executeWithoutResult {
                mergeSender.save(candidate, if (obstacle.first) AutoMergeStatus.ACTIVE else AutoMergeStatus.WAITING, obstacle.reason)
                // 넘긴다고 적지 않고 사람을 기다린다. 지적한 것이 남아 있으면 그것만은 알린다.
                if (obstacle.reason == AutoMergeJudge.CI_FAILED) findingsReporter.remind(task, candidate.number)
            }
            null -> {}
        }
    }

    // 넘긴 PR은 무언가 바뀌었을 때만 다시 본다. PR의 updated_at이 바뀌지 않는 것도 있어 가끔은 그냥 본다.
    private fun isUnchanged(last: AutoMergeState, now: PullRequestSnapshot, policy: AutoMergePolicy): Boolean =
        last.status == AutoMergeStatus.HELD && last.headCommit == now.headCommit && last.policyVersion == policy.version &&
            !now.updatedAt.isAfter(last.updatedAt) && last.updatedAt.isAfter(Instant.now(clock).minus(LOOK_ANYWAY))

    // 한 걸음을 뗀다. 상태를 이미 저장했거나 바꿀 것이 없으면 null이다. 값싼 것부터 본다. GitHub를 더 부르거나 AI를 쓰는 것은 뒤에 둔다.
    private fun advance(candidate: MergeCandidate): MergeObstacle? {
        autoMergeJudge.findUnready(candidate)?.let { return it }
        // 차례를 기다리는 동안 바뀐 것이 없으면 파일과 댓글을 다시 읽지 않는다.
        if (isStillWaiting(candidate) && autoMergeRepository.hasOtherActive(candidate.projectId, candidate.task.id)) return MergeObstacle.Wait(NEXT, first = false)
        val fixes: List<TaskFix> = taskFixReader.findAll(candidate.task.id)
        val files: List<ChangedFile> by lazy { autoMergeJudge.findFiles(candidate) }
        val found: MergeObstacle? by lazy { autoMergeJudge.findManual(candidate, fixes) { files } }
        val review: TaskFix? = autoMergeJudge.findReview(candidate, fixes) { found }
        autoMergeJudge.findReviewProblem(candidate, review, fixes) { files }?.let { return it }
        // 사람이 병합할 PR이면 그 까닭.
        val manual: MergeObstacle.Hold? = when (val obstacle: MergeObstacle? = found) {
            is MergeObstacle.Wait -> return obstacle
            is MergeObstacle.Hold -> obstacle
            null -> null
        }
        // 서로 기준 branch를 바꿔 다시 돌게 하지 않도록 프로젝트마다 하나씩 한다.
        if (manual == null && autoMergeRepository.hasOtherActive(candidate.projectId, candidate.task.id)) return MergeObstacle.Wait(NEXT, first = false)
        // 고치면 commit이 바뀌므로 기준 branch를 합치기 전에 한다.
        if (review?.result == FixResult.RETURNED) return startFix(candidate, review, first = manual == null)
        // 사람이 보기로 한 파일이 있으면 깊은 리뷰를 하지 않는다. 그 결과가 어떻든 사람에게 간다.
        val doubt: String? = if (manual != null && (candidate.mode == ReviewMode.MERGE || AutoMergeRules(candidate.policy).findBlocker(files) != null)) null else autoMergeJudge.findDoubt(candidate, fixes, files)
        val deepReview: TaskFix? = if (doubt == null) null else autoMergeJudge.findReview(candidate, fixes, isDeep = true) { found }
        autoMergeJudge.findReviewProblem(candidate, deepReview, fixes) { files }?.let { return it }
        val isReviewed: Boolean = review != null && (doubt == null || deepReview != null)
        val deepFor: String? = doubt.takeIf { review != null }
        // 시킨 병합이 끝나는 중일 수 있다. commit을 바꾸거나 새로 리뷰하지 않는다.
        if (!isReviewed && mergeSender.isSent(candidate)) return null
        if (manual != null) return if (isReviewed) MergeObstacle.Hold(manual.reason, deepReview ?: review) else AutoMergeRules(candidate.policy).findUnreadable(files)?.let { MergeObstacle.Hold(it) } ?: startReview(candidate, fixes, deepFor, first = false)
        val base: BaseComparison = autoMergeJudge.compareToBase(candidate)
        if (base.behind > 0) return if (mergeSender.isSent(candidate)) null else mergeSender.updateBranch(candidate)
        autoMergeJudge.findBaseProblem(candidate, base)?.let { return it }
        return if (!isReviewed) startReview(candidate, fixes, deepFor, first = true)
        else mergeSender.merge(candidate, pullRequestWriter.mergeMessage(candidate.task, checkNotNull(candidate.policy.reviewer))) { it.modeOf(candidate.task) == ReviewMode.MERGE && it.version == candidate.policy.version }
    }

    // deepFor가 있으면 깊은 리뷰다. first면 병합할 PR이라 리뷰하는 동안 차례를 쥔다.
    private fun startReview(candidate: MergeCandidate, fixes: List<TaskFix>, deepFor: String?, first: Boolean): MergeObstacle = with(candidate) {
        val reviewer: String = checkNotNull(policy.reviewer)
        autoMergeJudge.findReviewerProblem(this, fixes)?.let { return it }
        // 시작하지 못했는데 자리를 쥐면, 그 다른 작업이 기다리는 PR까지 막아 아무것도 움직이지 않을 수 있다.
        if (!fixStarter.start(task, head, FixCause.MergeReview(reviewer, deepFor = deepFor))) return MergeObstacle.Wait("같은 이슈의 다른 작업이 끝나면 리뷰합니다.", first = false)
        return MergeObstacle.Wait(if (deepFor == null) "$reviewer 에이전트가 리뷰합니다." else "$reviewer 에이전트가 심층 리뷰를 진행합니다. $deepFor", first)
    }

    private fun startFix(candidate: MergeCandidate, review: TaskFix, first: Boolean): MergeObstacle = with(candidate) {
        autoMergeJudge.findFixProblem(this)?.let { return it }
        if (!fixStarter.start(task, head, FixCause.Findings(review.report.orEmpty()))) return MergeObstacle.Wait("같은 이슈의 다른 작업이 끝나면 리뷰 지적 사항을 수정합니다.", first = false)
        return MergeObstacle.Wait("리뷰 지적 사항을 수정합니다.", first)
    }

    private fun hold(candidate: MergeCandidate, obstacle: MergeObstacle.Hold) = with(candidate) {
        val notice: String = mergeSender.noticeOf(this, obstacle)
        if (last?.status != AutoMergeStatus.HELD || last.reason != obstacle.reason) log.info("PR을 사람에게 넘긴다: task={}, pr={}, {}", task.id.value, number, obstacle.reason)
        transactionTemplate.executeWithoutResult {
            mergeSender.save(this, AutoMergeStatus.HELD, obstacle.reason, notice)
            if (last?.notified != notice && !isVerdictTold(this, obstacle.review)) findingsReporter.hold(task, number, obstacle, mode)
        }
    }

    // 병합 가능하다는 판정을 이미 알렸고 그 뒤에 설정만 바뀌었다. 이유의 글이 달라졌어도 사람이 할 일은 그대로다. 설정을 바꿀 때마다 열린 PR 모두에 리뷰한 글을 다시 달지 않는다. 지금의 이유는 화면에 있다.
    private fun isVerdictTold(candidate: MergeCandidate, review: TaskFix?): Boolean =
        candidate.last?.policyVersion != candidate.policy.version && review?.isReviewPassed == true && findingsReporter.isVerdictTold(review)

    // PR을 읽은 뒤 저장하기 전에 바뀐 것은 그다음에 본다(OVERLAP).
    private fun isStillWaiting(candidate: MergeCandidate): Boolean = with(candidate) {
        last?.status == AutoMergeStatus.WAITING && last.reason == NEXT && last.headCommit == head && last.policyVersion == policy.version && !now.updatedAt.isAfter(last.updatedAt.minus(OVERLAP))
    }

    companion object {
        private const val NEXT = "먼저 병합할 PR을 기다립니다."
        private val OVERLAP: Duration = Duration.ofMinutes(1)
        private val LOOK_ANYWAY: Duration = Duration.ofMinutes(10)
    }
}
