package com.ade.domain

import com.ade.ConditionalOnWorker
import com.ade.storage.AutoMergeRepository
import com.ade.storage.InquiryRepository
import com.ade.storage.PullRequestRepository
import com.ade.storage.ReplyRepository
import com.ade.storage.TaskAttemptRepository
import com.ade.storage.TaskRepository
import java.time.Clock
import java.time.Duration
import java.time.Instant
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Component
import org.springframework.transaction.support.TransactionTemplate

// 규칙(AutoMergePolicy)에 맞는 PR을 병합까지 한 걸음씩 옮긴다. PullRequestTracker가 PR을 볼 때마다 부르고, 한 번에 한 걸음만 한다.
// 차례: CI 통과 -> 바뀐 파일의 규칙 -> 기준 branch 합치기 -> (다시 CI) -> 별도 에이전트의 리뷰 -> 병합. 어디서든 규칙에 어긋나면 이유와 함께 사람에게 넘긴다.
// 리뷰와 CI는 지금의 마지막 commit에서 통과한 것만 친다.
@Component
@ConditionalOnWorker
class AutoMerger(
    private val autoMergeRepository: AutoMergeRepository,
    private val autoMergeLock: AutoMergeLock,
    private val pullRequestRepository: PullRequestRepository,
    private val pullRequests: PullRequests,
    private val pullRequestComments: PullRequestComments,
    private val pullRequestWriter: PullRequestWriter,
    private val ciRuns: CiRuns,
    private val taskRepository: TaskRepository,
    private val taskReader: TaskReader,
    private val taskFixReader: TaskFixReader,
    private val inquiryRepository: InquiryRepository,
    private val taskAttemptRepository: TaskAttemptRepository,
    private val taskBudgetPolicy: TaskBudgetPolicy,
    private val agentReader: AgentReader,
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
        val candidate = Candidate(task, projectId, checkNotNull(pullRequestRepository.find(id)), now, policy, last)
        when (val step: Step = decide(candidate)) {
            is Step.Hold -> hold(candidate, step)
            is Step.Wait -> transactionTemplate.executeWithoutResult { save(candidate, if (step.first) AutoMergeStatus.ACTIVE else AutoMergeStatus.WAITING, step.reason) }
            Step.Done -> {}
        }
    }

    // PR이 병합된 것을 알아챘다. 병합을 시키고 답을 받지 못했던 것이면 서버가 병합한 것으로 적는다.
    fun confirmMerged(id: TaskId, mergeCommit: String?) {
        val state: AutoMergeState = autoMergeRepository.find(id)?.takeIf { it.status == AutoMergeStatus.MERGING } ?: return
        finish(taskReader.read(id), checkNotNull(pullRequestRepository.find(id)).number, state, mergeCommit)
    }

    private class Candidate(
        val task: Task,
        val projectId: ProjectId,
        val pullRequest: PullRequest,
        val now: PullRequestSnapshot,
        val policy: AutoMergePolicy,
        val last: AutoMergeState?,
    ) {
        val head: String = now.headCommit
        val repository: RepositoryRef = task.repository
        val number: Int = pullRequest.number
    }

    private sealed interface Step {
        // 사람에게 넘긴다. detail은 댓글에만 적는다.
        class Hold(val reason: String, val detail: String? = null) : Step

        // 다음에 다시 본다. first면 이 프로젝트에서 이 PR이 먼저다.
        class Wait(val reason: String, val first: Boolean) : Step

        // 상태를 이미 저장했거나 바꿀 것이 없다.
        data object Done : Step
    }

    // 넘긴 PR은 무언가 바뀌었을 때만 다시 본다. PR의 updated_at이 바뀌지 않는 것도 있어 가끔은 그냥 본다.
    private fun isUnchanged(last: AutoMergeState, now: PullRequestSnapshot, policy: AutoMergePolicy): Boolean =
        last.status == AutoMergeStatus.HELD && last.headCommit == now.headCommit && last.policyVersion == policy.version &&
            !now.updatedAt.isAfter(last.updatedAt) && last.updatedAt.isAfter(Instant.now(clock).minus(LOOK_ANYWAY))

    // 값싼 것부터 본다. GitHub를 더 부르거나 AI를 쓰는 것은 뒤에 둔다.
    private fun decide(candidate: Candidate): Step = with(candidate) {
        // Goal이 끝난 뒤 다시 맡겨 거기서 빠진 작업(TaskRetrier)이다. 그대로 두면 병합할 자리를 쥐고 있어 다음 Goal의 PR이 모두 기다린다.
        if (policy.goalOnly && task.goalId == null) return Step.Hold(LEFT_GOAL)
        task.goalId?.let { goalGate.findStop(it) }?.let { return stop(it) }
        findProblem(this)?.let { return it }
        waitForCi(this)?.let { return it }
        when (now.mergeability) {
            Mergeability.BLOCKED -> return waitOrHold(this, "저장소의 보호 규칙이 병합을 막고 있습니다. 필요한 승인이나 검사를 GitHub에서 확인합니다.")
            Mergeability.UNSTABLE -> return waitOrHold(this, "GitHub Actions 말고도 통과하지 못한 검사가 있습니다.")
            Mergeability.UNKNOWN -> return Step.Wait("병합할 수 있는지 GitHub가 계산하고 있습니다.", first = false)
            Mergeability.READY -> {}
        }
        val fixes: List<TaskFix> = taskFixReader.findAll(task.id)
        // 규칙에서 리뷰할 에이전트를 바꾸면 다시 리뷰한다. 그만뒀거나 취소한 것은 리뷰하지 않은 것이다.
        val review: TaskFix? = fixes.lastOrNull { it.headCommit == head && it.result in REVIEWED && (it.cause as? FixCause.MergeReview)?.reviewer == policy.reviewer }
        if (review != null && review.result != FixResult.APPROVED) return Step.Hold("리뷰한 에이전트(${policy.reviewer})가 병합해도 된다고 하지 않았습니다.", review.report)
        // 서로 기준 branch를 바꿔 다시 돌게 하지 않도록 프로젝트마다 하나씩 한다.
        if (autoMergeRepository.hasOtherActive(projectId, task.id)) return Step.Wait("앞의 PR이 병합되기를 기다립니다.", first = false)
        val files: List<ChangedFile> = pullRequests.findFiles(repository, number)
        AutoMergeRules(policy).findProblem(files)?.let { return Step.Hold(it) }
        findRemark(this, fixes)?.let { return it }
        // 사람이 충돌을 풀어 합친 commit에는 손으로 고친 것이 들어 있을 수 있다.
        if (pullRequests.countPersonMerges(repository, number) > 0) return Step.Hold("사람이 기준 branch를 합쳤습니다.")

        val base: BaseComparison = pullRequests.compareToBase(repository, task.baseBranch, head)
        if (base.behind > 0) return updateBranch(this)
        when (ciRuns.readPushStatus(repository, task.baseBranch, base.baseCommit)) {
            CiStatus.RUNNING -> return Step.Wait("기준 branch의 CI가 끝나기를 기다립니다.", first = true)
            CiStatus.FAILED -> return Step.Wait("기준 branch의 CI가 실패해 있어 고쳐질 때까지 병합하지 않습니다.", first = true)
            CiStatus.PASSED, CiStatus.STOPPED -> {}
            // 방금 병합한 commit의 CI가 아직 시작하지 않았을 수 있다. 실패할 것 위에 하나를 더 얹지 않는다.
            null -> if (autoMergeRepository.isWatching(projectId, Instant.now(clock).minus(BASE_CI_START_LIMIT))) return Step.Wait("기준 branch의 CI가 시작되기를 기다립니다.", first = true)
        }
        return if (review == null) startReview(this, fixes) else merge(this, review)
    }

    // 상한에 닿은 것은 계속하라고 하면 이어 간다. 자리는 내준다.
    private fun stop(hold: GoalHold): Step = when (hold) {
        GoalHold.ENDED -> Step.Hold("이 PR이 속한 Goal이 끝났거나 멈췄습니다.")
        GoalHold.LIMITED -> Step.Wait(GOAL_LIMITED, first = false)
    }

    private fun findProblem(candidate: Candidate): Step.Hold? = with(candidate) {
        when {
            now.isDraft -> Step.Hold("초안(draft) PR입니다.")
            now.baseBranch != task.baseBranch -> Step.Hold("PR의 기준 branch가 작업을 맡길 때와 다릅니다.")
            pullRequest.personCommits > 0 -> Step.Hold("사람이 commit을 더했습니다.")
            pullRequest.conflicted -> Step.Hold("기준 branch와 충돌합니다. PR에 `/ade`라고 댓글을 쓰면 풀고 다시 봅니다.")
            else -> null
        }
    }

    // 다른 검사가 아직 돌고 있을 수 있다. 기다려도 그대로면 넘긴다.
    private fun waitOrHold(candidate: Candidate, problem: String): Step =
        if (sinceOf(candidate).isBefore(Instant.now(clock).minus(CI_START_LIMIT))) Step.Hold(problem) else Step.Wait("다른 검사가 끝나기를 기다립니다.", candidate.last?.status == AutoMergeStatus.ACTIVE)

    // 지금의 마지막 commit을 처음 본 때.
    private fun sinceOf(candidate: Candidate): Instant = candidate.last?.takeIf { it.headCommit == candidate.head }?.headSince ?: Instant.now(clock)

    // CI를 통과했으면 null이다.
    private fun waitForCi(candidate: Candidate): Step? = with(candidate) {
        // 기준 branch를 합치고 CI를 기다리는 사이에 다른 PR이 먼저 병합되지 않게 자리를 지킨다.
        val wasFirst: Boolean = last?.status == AutoMergeStatus.ACTIVE
        when (pullRequest.ciStatus) {
            CiStatus.PASSED -> null
            CiStatus.RUNNING -> Step.Wait("CI가 끝나기를 기다립니다.", wasFirst)
            // 고치기를 시작했거나 사람을 기다린다(CiFixStarter).
            CiStatus.FAILED -> Step.Wait(CI_FAILED, first = false)
            CiStatus.STOPPED -> Step.Hold("CI가 취소됐거나 사람의 승인을 기다립니다.")
            null -> if (sinceOf(this).isBefore(Instant.now(clock).minus(CI_START_LIMIT))) Step.Hold("CI가 돌지 않습니다. GitHub Actions의 CI를 통과한 PR만 스스로 병합합니다.") else Step.Wait("CI가 시작되기를 기다립니다.", wasFirst)
        }
    }

    // 사람이 의견을 남겼으면 읽고 판단하는 것도 사람이다. "/ade"로 시켜 이미 한 것과 서버가 물어 받은 답까지는 끝난 대화다. 받지 않은 답은 남은 의견이다.
    private fun findRemark(candidate: Candidate, fixes: List<TaskFix>): Step.Hold? {
        val handled: Set<String> = fixes.filter { it.result != FixResult.DROPPED }.flatMap { (it.cause as? FixCause.ReviewRequest)?.remarks.orEmpty() }.map { Remark.keyOf(it) }.toSet()
        val remarks: List<Remark> = pullRequestComments.findAll(candidate.repository, candidate.number)
        val inquiries: List<Inquiry> = inquiryRepository.findAll(candidate.repository, candidate.number)
        val open: Remark = remarks.firstOrNull {
            it.author.trusted && !it.isFromServer && it.key !in handled && !(it.isRequest && it.text.isEmpty()) && (InquiryRemark.of(it, inquiries) as? InquiryRemark.Closed)?.isSame != true
        } ?: return null
        return Step.Hold("사람이 남긴 의견이 있습니다: ${open.url}")
    }

    // 따로 통과한 PR 둘을 합치면 깨질 수 있다. 합친 commit에서 CI와 리뷰를 다시 한다.
    private fun updateBranch(candidate: Candidate): Step = with(candidate) {
        if (!projectGate.isWritable(repository)) return Step.Done
        // GitHub는 부탁을 받은 뒤에 합치고, 하지 못해도 알려 주지 않는다. 자리를 쥔 채 끝없이 기다리지 않는다.
        if (last?.status == AutoMergeStatus.ACTIVE && last.headCommit == head && last.reason == UPDATING) {
            return if (last.updatedAt.isBefore(Instant.now(clock).minus(UPDATE_LIMIT))) Step.Hold("GitHub에 기준 branch를 합치게 했지만 합쳐지지 않았습니다. PR에서 직접 합칩니다.") else Step.Done
        }
        val refused: String = pullRequests.updateBranch(repository, number, head) ?: return Step.Wait(UPDATING, first = true)
        // 앞에서 합치게 한 것이 늦게 끝났거나 사람이 commit을 더했다.
        if (pullRequests.read(repository, number).headCommit != head) return Step.Done
        return Step.Hold("기준 branch를 합치지 못했습니다($refused).")
    }

    private fun startReview(candidate: Candidate, fixes: List<TaskFix>): Step = with(candidate) {
        val reviewer: String = checkNotNull(policy.reviewer)
        if (agentReader.findForTask(reviewer) == null) return Step.Hold("리뷰할 에이전트($reviewer)가 등록되어 있지 않습니다.")
        val reviews: Set<Int> = fixes.filter { it.cause is FixCause.MergeReview }.map { it.number }.toSet()
        // 작업을 맡길 때 다른 에이전트를 골랐거나, 이어 맡은(fallback) 에이전트일 수 있다.
        if (taskReader.readHistory(task.id).attempts.any { it.fixNumber !in reviews && it.agentName == reviewer }) return Step.Hold("리뷰할 에이전트($reviewer)가 이 PR의 코드를 썼습니다.")
        if (task.goalId != null && goalGate.findHold(task.goalId) != null) return Step.Wait(GOAL_SPENT, first = false)
        val budget = TaskBudget(taskBudgetPolicy.limitUsd, taskAttemptRepository.sumCosts(task.id))
        if (budget.isSpent) return Step.Hold("${budget.description} 리뷰를 시작하지 않습니다.")
        // 시작하지 못했는데 자리를 쥐면, 그 다른 작업이 기다리는 PR까지 막아 아무것도 움직이지 않을 수 있다.
        if (!fixStarter.start(task, head, FixCause.MergeReview(reviewer))) return Step.Wait("같은 이슈의 다른 작업이 끝나면 리뷰합니다.", first = false)
        return Step.Wait("$reviewer 에이전트가 리뷰합니다.", first = true)
    }

    private fun merge(candidate: Candidate, review: TaskFix): Step = with(candidate) {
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
            if (!merging) return@locking Step.Done
            val reviewer: String = checkNotNull(policy.reviewer)
            when (val result: MergeResult = pullRequests.merge(repository, number, head, policy.method, pullRequestWriter.mergeTitle(task, number), pullRequestWriter.mergeMessage(task, reviewer))) {
                is MergeResult.Merged -> {
                    log.info("PR을 병합했다: task={}, pr={}, commit={}", task.id.value, number, result.commit)
                    finish(task, number, checkNotNull(autoMergeRepository.find(task.id)), result.commit)
                    Step.Done
                }
                MergeResult.Moved -> Step.Wait("그사이 PR이나 기준 branch가 바뀌어 다시 봅니다.", first = true)
                is MergeResult.Refused -> Step.Hold("GitHub가 병합을 거절했습니다(${result.reason}).")
            }
        }
    }

    // PR이 병합된 것은 다음에 PR을 읽을 때 저장한다(PullRequestTracker). 이 작업을 기다리던 작업은 그때 시작한다.
    private fun finish(task: Task, number: Int, state: AutoMergeState, mergeCommit: String?) {
        val now: Instant = Instant.now(clock)
        val review: TaskFix? = taskFixReader.findAll(task.id).lastOrNull { it.cause is FixCause.MergeReview && it.result == FixResult.APPROVED }
        transactionTemplate.executeWithoutResult {
            autoMergeRepository.save(state.copy(status = AutoMergeStatus.MERGED, reason = null, mergeCommit = mergeCommit, updatedAt = now, after = AfterMerge.WATCHING.takeIf { mergeCommit != null }))
            replyRepository.append(Reply.of(task.repository, number, pullRequestWriter.merged((review?.cause as? FixCause.MergeReview)?.reviewer.orEmpty(), review?.report), now))
        }
    }

    private fun hold(candidate: Candidate, step: Step.Hold) = with(candidate) {
        val notice: String = "$head ${step.reason}".take(MAX_NOTICE_LENGTH)
        if (last?.status != AutoMergeStatus.HELD || last.reason != step.reason) log.info("PR을 사람에게 넘긴다: task={}, pr={}, {}", task.id.value, number, step.reason)
        transactionTemplate.executeWithoutResult {
            save(this, AutoMergeStatus.HELD, step.reason, notice)
            if (last?.notified != notice) replyRepository.append(Reply.of(repository, number, pullRequestWriter.mergeHeld(step.reason, step.detail), Instant.now(clock)))
        }
    }

    private fun save(candidate: Candidate, status: AutoMergeStatus, reason: String, notified: String? = candidate.last?.notified) = with(candidate) {
        autoMergeRepository.save(AutoMergeState(task.id, status, head, sinceOf(this), reason.take(MAX_REASON_LENGTH), notified, policy.version, mergeCommit = null, Instant.now(clock)))
    }

    companion object {
        // Goal이 이 이유를 보고 다음에 할 것을 고른다(GoalProgressReader).
        const val GOAL_LIMITED = "이 PR이 속한 Goal이 상한에 닿아 더 할지 답을 기다립니다."
        const val GOAL_SPENT = "이 PR이 속한 Goal에 리뷰할 금액이 남지 않았습니다."
        const val CI_FAILED = "CI가 실패했습니다."
        private const val LEFT_GOAL = "끝난 Goal의 작업을 다시 맡겨 Goal에서 빠졌습니다. 이 프로젝트에서는 Goal의 PR만 스스로 병합합니다."

        private val TRYING: Set<AutoMergeStatus?> = setOf(AutoMergeStatus.ACTIVE, AutoMergeStatus.WAITING)
        private val LOOK_ANYWAY: Duration = Duration.ofMinutes(10)

        private val REVIEWED: Set<FixResult> = setOf(FixResult.APPROVED, FixResult.HELD)
        private const val UPDATING = "GitHub가 기준 branch를 합치고 있습니다. 합친 뒤 CI를 다시 기다립니다."
        private val UPDATE_LIMIT: Duration = Duration.ofMinutes(10)

        // push한 뒤 이만큼 지나도 CI가 없으면 CI가 없는 저장소로 본다. 다른 검사도 이만큼만 기다린다.
        private val CI_START_LIMIT: Duration = Duration.ofMinutes(30)

        // 기준 branch에는 CI가 없는 저장소가 많아 짧게 기다린다.
        private val BASE_CI_START_LIMIT: Duration = Duration.ofMinutes(10)
        private const val MAX_REASON_LENGTH = 500
        private const val MAX_NOTICE_LENGTH = 600
    }
}
