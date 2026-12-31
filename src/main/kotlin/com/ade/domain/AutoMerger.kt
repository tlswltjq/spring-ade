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
        // 고치거나 리뷰하는 중이면 끝난 뒤에 본다.
        if (policy.mode == ReviewMode.OFF || task.status !in RESTING || (task.status != TaskStatus.PR_OPENED && policy.modeOf(task) != ReviewMode.MERGE)) return
        val last: AutoMergeState? = autoMergeRepository.find(id)
        // 병합했지만 GitHub가 아직 열린 PR이라고 답했다.
        if (last?.status == AutoMergeStatus.MERGED) return
        if (last != null && isUnchanged(last, task, now, policy)) return
        try {
            advance(task, projectId, policy, last, now)
        } catch (e: CommitUnreadableException) {
            // Approve한 변경인지 알 수 없다. 다르다고 보면 받은 승인을 버린다. 앞에서 본 것을 그대로 두고 다음에 다시 받는다. 자리는 다른 PR에 내준다.
            log.warn("Approve한 커밋을 받지 못했다. 나중에 다시 한다: task={}, {}", id.value, e.cause.toString())
            if (last == null) mergeSender.save(MergeCandidate(task, projectId, checkNotNull(pullRequestRepository.find(id)), now, policy, last), AutoMergeStatus.WAITING, AutoMergeState.UNREADABLE)
            else if (last.reason != AutoMergeState.UNREADABLE && last.status != AutoMergeStatus.MERGING) autoMergeRepository.save(last.copy(status = AutoMergeStatus.WAITING, reason = AutoMergeState.UNREADABLE, updatedAt = Instant.now(clock)))
        }
    }

    private fun advance(task: Task, projectId: ProjectId, policy: AutoMergePolicy, last: AutoMergeState?, now: PullRequestSnapshot) {
        val candidate: MergeCandidate = withValidApproval(MergeCandidate(task, projectId, checkNotNull(pullRequestRepository.find(task.id)), now, policy, last, question = last?.inquiryId?.let { inquiryDesk.read(it) }, readApproval = mergeApprovalReader::read))
        if (task.status != TaskStatus.PR_OPENED && !autoMergeJudge.isTakenUp(candidate)) return leave(candidate)
        when (val obstacle: MergeObstacle? = advance(candidate)?.let { if (task.status != TaskStatus.PR_OPENED && it.reason == AutoMergeJudge.CI_FAILED) CI_LEFT else it }) {
            is MergeObstacle.Hold -> if (!mergeSender.isSent(candidate)) hold(candidate, obstacle)
            is MergeObstacle.Wait -> if (!mergeSender.isSent(candidate)) transactionTemplate.executeWithoutResult {
                mergeSender.save(candidate, if (obstacle.first) AutoMergeStatus.ACTIVE else AutoMergeStatus.WAITING, obstacle.reason)
                // 넘긴다고 적지 않고 사람을 기다린다. 지적한 것이 남아 있으면 그것만은 알린다.
                if (obstacle.reason == AutoMergeJudge.CI_FAILED) findingsReporter.remind(task, candidate.number)
            }
            null -> {}
        }
    }

    // 적어 둔 Approve를 취소했거나, 그 뒤에 변경이 달라졌거나, 결정권자가 바뀌었으면 승인 없이 처음부터 본다. 저장할 때도 지운다. 남겨 두면 그사이 리뷰어가 적은 문제를 지나쳐 앞의 Approve로 병합할 수 있다.
    // 다른 까닭으로 막혀 있으면 GitHub에 묻지 않는다.
    private fun withValidApproval(candidate: MergeCandidate): MergeCandidate =
        if (candidate.question == null || candidate.approval?.isRecorded == true) candidate else candidate.withoutQuestion()

    // 실패하거나 취소한 것은 이미 알렸다(FixReporter). 상태만 적어, PR이 그대로면 GitHub에 다시 묻지 않는다. 그 뒤에 같은 commit을 넘기며 적은 이유가 있으면, 사람이 그만둘 때까지 그대로 둔다. 시킨 병합이 끝나는 중일 수 있으면 기다린다.
    private fun leave(candidate: MergeCandidate): Unit = with(candidate) {
        if (mergeSender.isSent(this)) return
        val kept: String? = last?.takeIf { it.status == AutoMergeStatus.HELD && it.headCommit == head && it.updatedAt.isAfter(task.updatedAt) && it.closedAt?.isBefore(it.updatedAt) != false }?.reason
        transactionTemplate.executeWithoutResult { mergeSender.save(this, AutoMergeStatus.HELD, kept ?: if (task.status == TaskStatus.FAILED) FAILED else CANCELED, inquiryId = null) }
    }

    // 넘긴 PR은 무언가 바뀌었을 때만 다시 본다. 그 뒤에 고치거나 리뷰했거나 사람이 작업을 그만뒀으면 PR이 그대로여도 본다. PR의 updated_at이 바뀌지 않는 것도 있어 가끔은 그냥 본다.
    private fun isUnchanged(last: AutoMergeState, task: Task, now: PullRequestSnapshot, policy: AutoMergePolicy): Boolean =
        last.status == AutoMergeStatus.HELD && last.headCommit == now.headCommit && last.policyVersion == policy.version &&
            !now.updatedAt.isAfter(last.updatedAt) && !task.updatedAt.isAfter(last.updatedAt) && last.closedAt?.isAfter(last.updatedAt) != true && last.updatedAt.isAfter(Instant.now(clock).minus(LOOK_ANYWAY))

    // 한 걸음을 뗀다. 상태를 이미 저장했거나 바꿀 것이 없으면 null이다. 값싼 것부터 본다. GitHub를 더 부르거나 AI를 쓰는 것은 뒤에 둔다.
    private fun advance(candidate: MergeCandidate): MergeObstacle? {
        autoMergeJudge.findUnready(candidate)?.let { return it }
        // 차례를 기다리는 동안 바뀐 것이 없으면 파일과 댓글을 다시 읽지 않는다.
        if (isStillWaiting(candidate) && autoMergeRepository.hasOtherActive(candidate.projectId, candidate.task.id)) return MergeObstacle.Wait(NEXT, first = false)
        val fixes: List<TaskFix> = taskFixReader.findAll(candidate.task.id)
        val files: List<ChangedFile> by lazy { autoMergeJudge.findFiles(candidate) }
        val found: MergeObstacle? by lazy { autoMergeJudge.findManual(candidate, fixes) { files } }
        val isApproved = candidate.question != null
        val review: TaskFix? = if (isApproved) null else autoMergeJudge.findReview(candidate, fixes) { found }
        // GitHub 자체가 병합을 막으면 등급을 승인해도 병합할 수 없다.
        if (review != null && candidate.mode == ReviewMode.MERGE) {
            val blocked = found
            if (blocked is MergeObstacle.Hold && blocked.approval == ApprovalScope.NONE) return MergeObstacle.Hold(blocked.reason, review)
        }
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
        if (review?.result == FixResult.RETURNED && !autoMergeJudge.isFindingAccepted(candidate, review, fixes)) return startFix(candidate, review, first = manual == null)
        // 사람이 보기로 한 파일이 있으면 깊은 리뷰를 하지 않는다. 그 결과가 어떻든 사람에게 간다.
        val doubt: String? = if (isApproved || manual != null && (candidate.mode == ReviewMode.MERGE || AutoMergeRules(candidate.policy).findBlocker(files) != null)) null else autoMergeJudge.findDoubt(candidate, fixes, files)
        val deepReview: TaskFix? = if (doubt == null) null else autoMergeJudge.findReview(candidate, fixes, isDeep = true) { found }
        autoMergeJudge.findReviewProblem(candidate, deepReview, fixes) { files }?.let { return it }
        val isReviewed: Boolean = isApproved || (if (review == null) autoMergeJudge.isUnreviewedAccepted(candidate, fixes) else doubt == null || deepReview != null)
        val deepFor: String? = doubt.takeIf { review != null }
        // 시킨 병합이 끝나는 중일 수 있다. commit을 바꾸거나 새로 리뷰하지 않는다.
        if (!isReviewed && mergeSender.isSent(candidate)) return null
        if (!isReviewed) AutoMergeRules(candidate.policy).findUnreadable(files)?.let { return MergeObstacle.Hold(it) }
        if (manual != null) return if (isReviewed) MergeObstacle.Hold(manual.reason, deepReview ?: review, manual.approval) else startReview(candidate, fixes, deepFor, first = false)
        val base: BaseComparison = autoMergeJudge.compareToBase(candidate)
        // 시킨 병합이 끝나는 중일 수 있다. commit을 바꾸거나 새로 리뷰하지 않는다.
        if ((base.behind > 0 || !isReviewed) && mergeSender.isSent(candidate)) return null
        // 모두 보았다. 기준 branch를 합치기 전에 적어야 합친 뒤에 다시 리뷰하지 않는다.
        if (isReviewed && !isApproved && !mergeSender.isSent(candidate)) candidate.approval?.let { return accept(candidate, it, deepReview ?: review) }
        if (base.behind > 0) return mergeSender.updateBranch(candidate)
        autoMergeJudge.findBaseProblem(candidate, base)?.let { return it }
        return if (!isReviewed) startReview(candidate, fixes, deepFor, first = true) else mergeSender.merge(candidate, pullRequestWriter.mergeMessage(candidate.task, findReviewer(candidate, fixes), candidate.question), candidate.question) { it.modeOf(candidate.task) == ReviewMode.MERGE && it.version == candidate.policy.version }
    }

    // 병합 commit에 적을, 이 변경을 리뷰한 에이전트. 리뷰하지 못한 채 Approve로 병합하면 없다.
    private fun findReviewer(candidate: MergeCandidate, fixes: List<TaskFix>): String? =
        if (candidate.question == null) candidate.policy.reviewer else fixes.find { it.reviewKey in candidate.question.told }?.let { (it.cause as FixCause.MergeReview).reviewer }

    // 최종 결정권자의 Approve로 병합하기로 했다. 누가 승인했는지 남긴다. 병합하면 그 댓글에 적으므로 여기서는 알리지 않는다.
    private fun accept(candidate: MergeCandidate, approval: MergeApproval, review: TaskFix?): MergeObstacle? = with(candidate) {
        val answer = ReviewAnswer(MergeDecision.MERGE, approval.review)
        val question = InquiryDraft(InquirySubject.OfTask(task.id), repository, number, verdictWriter.approval(this, approval.review, review), decider = answer.by, told = setOfNotNull(review?.takeUnless { it.isReviewUnfinished }?.reviewKey))
        transactionTemplate.executeWithoutResult {
            val record: Inquiry = inquiryDesk.record(question, answer, isTold = false)
            mergeSender.save(this, AutoMergeStatus.ACTIVE, "${answer.by}의 Approve를 확인했습니다. 곧 병합합니다.", inquiryId = record.id)
        }
        log.info("최종 결정권자의 Approve로 병합한다: task={}, pr={}, {}", task.id.value, number, answer.url)
        null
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
        val decider: String? = if (mode != ReviewMode.MERGE || obstacle.approval == ApprovalScope.NONE) null else decisionMakers.find(projectId, repository, policy)
        val unused: MergeApproval? = findUnusedApproval(obstacle)
        if (last?.status != AutoMergeStatus.HELD || last.reason != obstacle.reason) log.info("PR을 사람에게 넘긴다: task={}, pr={}, {}", task.id.value, number, obstacle.reason)
        val changedDecider = decider != null && last?.awaitsApproval == true && last.notified?.startsWith("$head @$decider ") == false
        val isTold: Boolean = AutoMergeState.isTold(last?.notified, head, decider, unused?.review, obstacle.reason)
        transactionTemplate.executeWithoutResult {
            // 이미 알렸으면 알린 그대로 둔다. 전의 버전이 알린 것에는 Approve하는 법이 없어, 있다고 적으면 화면이 없는 댓글을 가리킨다(awaitsApproval).
            mergeSender.save(this, AutoMergeStatus.HELD, obstacle.reason, if (isTold) last?.notified else AutoMergeState.noticeOf(head, decider, unused?.review, obstacle.reason))
            if (!isTold && (changedDecider || !isVerdictTold(this, obstacle.review))) findingsReporter.hold(task, number, obstacle, mode, guide = decider?.let { pullRequestWriter.approvalGuide(it, now.author, decisionMakers.isMember(projectId, it), unused) })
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
        // PR을 볼 수 있는 상태. 나머지는 ADE가 고치거나 리뷰하고 있다.
        val RESTING: Set<TaskStatus> = setOf(TaskStatus.PR_OPENED, TaskStatus.FAILED, TaskStatus.CANCELED)

        private const val FAILED = "이 PR의 마지막 작업이 실패했습니다. 최종 결정권자가 Approve하면 현재 코드로 병합을 이어서 진행합니다."
        private const val CANCELED = "이 PR의 마지막 작업을 취소했습니다. 이후 최종 결정권자가 새로 Approve하면 현재 코드로 병합을 이어서 진행합니다."

        // CI를 고치는 것은 작업이 PR_OPENED일 때뿐이다(CiFixStarter).
        private val CI_LEFT = MergeObstacle.Hold("CI가 실패했습니다. 마지막 작업이 실패했거나 취소된 PR이라 ADE가 자동으로 수정하지 않습니다. 수정을 맡기려면 PR에 `/ade CI 실패를 수정해 줘`라고 댓글을 작성해 주세요.")
        private const val NEXT = "먼저 병합할 PR을 기다립니다."
        private val OVERLAP: Duration = Duration.ofMinutes(1)
        private val LOOK_ANYWAY: Duration = Duration.ofMinutes(10)
    }
}
