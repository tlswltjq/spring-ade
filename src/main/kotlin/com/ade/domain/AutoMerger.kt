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

// 규칙(AutoMergePolicy)에 맞는 PR을 병합까지 한 걸음씩 옮긴다. PullRequestTracker가 PR을 볼 때마다 부르고, 한 번에 한 걸음만 한다.
// 차례: CI 통과 -> 바뀐 파일의 규칙 -> 기준 branch 합치기 -> (다시 CI) -> 별도 에이전트의 리뷰 -> (고칠 것이 있으면 한 번 고치고 처음부터) -> (크기 같은 규칙에 걸렸으면 깊은 리뷰) -> 병합. 어디서든 규칙에 어긋나면 이유와 함께 사람에게 넘긴다.
// 넘긴 PR에 최종 결정권자가 Approve하면 그것을 적어 두고 병합한다. 그 뒤에 기준 branch를 합쳐도 CI만 다시 보고, 리뷰는 다시 하지 않는다.
// 리뷰와 CI는 지금의 마지막 commit에서 통과한 것만 친다. 병합해도 되는지는 AutoMergeJudge가 보고, 합치기와 병합을 시키는 것은 MergeSender가 한다. 여기서는 차례를 정하고 리뷰와 고치기를 시킨다.
@Component
@ConditionalOnWorker
class AutoMerger(
    private val autoMergeJudge: AutoMergeJudge,
    private val mergeSender: MergeSender,
    private val autoMergeRepository: AutoMergeRepository,
    private val pullRequestRepository: PullRequestRepository,
    private val pullRequestWriter: PullRequestWriter,
    private val verdictWriter: VerdictWriter,
    private val findingsReporter: FindingsReporter,
    private val mergeApprovalReader: MergeApprovalReader,
    private val decisionMakers: DecisionMakers,
    private val inquiryDesk: InquiryDesk,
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
        if (!policy.enabled || task.status != TaskStatus.PR_OPENED) return
        val last: AutoMergeState? = autoMergeRepository.find(id)
        // Goal을 시작하며 켠 규칙은 사람이 보려고 둔 다른 PR을 병합하지 않는다. 이미 병합하려던 것이면 아래에서 사람에게 넘긴다.
        if (policy.goalOnly && task.goalId == null && last?.status !in TRYING) return
        // 병합했지만 GitHub가 아직 열린 PR이라고 답했다.
        if (last?.status == AutoMergeStatus.MERGED) return
        if (last != null && isUnchanged(last, now, policy)) return
        val candidate = MergeCandidate(task, projectId, checkNotNull(pullRequestRepository.find(id)), now, policy, last, question = last?.inquiryId?.let { inquiryDesk.read(it) }, readApproval = mergeApprovalReader::read)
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
        autoMergeJudge.findProblem(candidate)?.let { return it }
        // 적어 둔 Approve를 취소했거나 그 뒤에 변경이 달라졌으면, 승인 없이 처음부터 본다.
        if (candidate.question != null && candidate.approval?.record == null) return advance(candidate.withoutQuestion())
        val isApproved: Boolean = candidate.question != null
        val fixes: List<TaskFix> = taskFixReader.findAll(candidate.task.id)
        val review: TaskFix? = if (isApproved) null else autoMergeJudge.findReview(candidate, fixes)
        autoMergeJudge.findReviewProblem(candidate, review, fixes)?.let { return it }
        // 서로 기준 branch를 바꿔 다시 돌게 하지 않도록 프로젝트마다 하나씩 한다.
        if (autoMergeRepository.hasOtherActive(candidate.projectId, candidate.task.id)) return MergeObstacle.Wait("먼저 병합할 PR을 기다립니다.", first = false)
        val files: List<ChangedFile> = autoMergeJudge.findFiles(candidate)
        autoMergeJudge.findContentProblem(candidate, fixes, files)?.let { return it }
        // 고치면 commit이 바뀌므로 기준 branch를 합치기 전에 한다.
        if (review?.result == FixResult.RETURNED && !autoMergeJudge.isFindingAccepted(candidate, review, fixes)) return startFix(candidate, review)
        val doubt: String? = if (isApproved) null else autoMergeJudge.findDoubt(candidate, fixes, files)
        val deepReview: TaskFix? = if (doubt == null) null else autoMergeJudge.findReview(candidate, fixes, isDeep = true)
        autoMergeJudge.findReviewProblem(candidate, deepReview, fixes)?.let { return it }
        val isReviewed: Boolean = isApproved || (if (review == null) isUnreviewedAccepted(candidate, fixes) else doubt == null || deepReview != null)
        val base: BaseComparison = autoMergeJudge.compareToBase(candidate)
        // 시킨 병합이 끝나는 중일 수 있다. commit을 바꾸거나 새로 리뷰하지 않는다.
        if ((base.behind > 0 || !isReviewed) && mergeSender.isSent(candidate)) return null
        // 모두 보았다. 기준 branch를 합치기 전에 적어야 합친 뒤에 다시 리뷰하지 않는다.
        if (isReviewed && !isApproved && !mergeSender.isSent(candidate)) candidate.approval?.let { return accept(candidate, it, review) }
        if (base.behind > 0) return mergeSender.updateBranch(candidate)
        autoMergeJudge.findBaseProblem(candidate, base)?.let { return it }
        return if (!isReviewed) startReview(candidate, fixes, deepFor = doubt.takeIf { review != null }) else mergeSender.merge(candidate, pullRequestWriter.mergeMessage(candidate.task, checkNotNull(candidate.policy.reviewer), candidate.question), candidate.question) { it.enabled && it.version == candidate.policy.version }
    }

    // 리뷰할 수 없다고 알렸고, 최종 결정권자가 그것을 보고도 Approve했는지.
    private fun isUnreviewedAccepted(candidate: MergeCandidate, fixes: List<TaskFix>): Boolean = autoMergeJudge.findReviewerProblem(candidate, fixes)?.let { candidate.isSettled(it) } == true

    // 최종 결정권자의 Approve로 병합하기로 했다. 누가 승인했는지 남긴다. 병합하면 그 댓글에 적으므로 여기서는 알리지 않는다.
    private fun accept(candidate: MergeCandidate, approval: MergeApproval, review: TaskFix?): MergeObstacle? = with(candidate) {
        val answer = ReviewAnswer(MergeDecision.MERGE, approval.review)
        val question = InquiryDraft(InquirySubject.OfTask(task.id), repository, number, verdictWriter.approval(this, review), decider = answer.by)
        transactionTemplate.executeWithoutResult {
            val record: Inquiry = inquiryDesk.record(question, answer, isTold = false)
            mergeSender.save(this, AutoMergeStatus.ACTIVE, "${answer.by}의 Approve를 확인했습니다. 곧 병합합니다.", inquiryId = record.id)
        }
        log.info("최종 결정권자의 Approve로 병합한다: task={}, pr={}, {}", task.id.value, number, answer.url)
        null
    }

    // deepFor가 있으면 깊은 리뷰다.
    private fun startReview(candidate: MergeCandidate, fixes: List<TaskFix>, deepFor: String?): MergeObstacle = with(candidate) {
        val reviewer: String = checkNotNull(policy.reviewer)
        autoMergeJudge.findReviewerProblem(this, fixes)?.let { return it }
        // 시작하지 못했는데 자리를 쥐면, 그 다른 작업이 기다리는 PR까지 막아 아무것도 움직이지 않을 수 있다.
        if (!fixStarter.start(task, head, FixCause.MergeReview(reviewer, deepFor = deepFor))) return MergeObstacle.Wait("같은 이슈의 다른 작업이 끝나면 리뷰합니다.", first = false)
        return MergeObstacle.Wait(if (deepFor == null) "$reviewer 에이전트가 리뷰합니다." else "$reviewer 에이전트가 심층 리뷰를 진행합니다. $deepFor", first = true)
    }

    private fun startFix(candidate: MergeCandidate, review: TaskFix): MergeObstacle = with(candidate) {
        autoMergeJudge.findFixProblem(this)?.let { return it }
        if (!fixStarter.start(task, head, FixCause.Findings(review.report.orEmpty()))) return MergeObstacle.Wait("같은 이슈의 다른 작업이 끝나면 리뷰 지적 사항을 수정합니다.", first = false)
        return MergeObstacle.Wait("리뷰 지적 사항을 수정합니다.", first = true)
    }

    private fun hold(candidate: MergeCandidate, obstacle: MergeObstacle.Hold) = with(candidate) {
        val notice: String = mergeSender.noticeOf(this, obstacle)
        if (last?.status != AutoMergeStatus.HELD || last.reason != obstacle.reason) log.info("PR을 사람에게 넘긴다: task={}, pr={}, {}", task.id.value, number, obstacle.reason)
        transactionTemplate.executeWithoutResult {
            mergeSender.save(this, AutoMergeStatus.HELD, obstacle.reason, notice)
            if (last?.notified != notice) findingsReporter.hold(task, number, obstacle, guide = if (obstacle.approval == ApprovalScope.NONE) null else pullRequestWriter.approvalGuide(decisionMakers.find(projectId, repository, policy), now.author))
        }
    }

    companion object {
        private val TRYING: Set<AutoMergeStatus?> = setOf(AutoMergeStatus.ACTIVE, AutoMergeStatus.WAITING, AutoMergeStatus.MERGING)
        private val LOOK_ANYWAY: Duration = Duration.ofMinutes(10)
    }
}
