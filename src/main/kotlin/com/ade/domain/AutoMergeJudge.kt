package com.ade.domain

import com.ade.ConditionalOnWorker
import com.ade.storage.AutoMergeRepository
import com.ade.storage.InquiryRepository
import com.ade.storage.TaskAttemptRepository
import java.time.Clock
import java.time.Duration
import java.time.Instant
import org.springframework.stereotype.Component

// PR을 규칙에 따라 스스로 병합해도 되는지 본다. 읽기만 한다. GitHub에 쓰지 않고, 저장하지 않고, agent를 실행하지 않는다.
// 실제로 병합하는 쪽(AutoMerger)과 켜기 전의 미리보기(AutoMergePreviewer)가 함께 쓴다. 병합을 막는 조건은 여기에만 더한다.
@Component
@ConditionalOnWorker
class AutoMergeJudge(
    private val autoMergeRepository: AutoMergeRepository,
    private val pullRequests: PullRequests,
    private val pullRequestComments: PullRequestComments,
    private val ciRuns: CiRuns,
    private val taskReader: TaskReader,
    private val inquiryRepository: InquiryRepository,
    private val taskAttemptRepository: TaskAttemptRepository,
    private val taskBudgetPolicy: TaskBudgetPolicy,
    private val agentReader: AgentReader,
    private val goalGate: GoalGate,
    private val fixPolicy: FixPolicy,
    private val clock: Clock,
) {
    // 이미 읽은 것만으로 본다. GitHub를 더 부르지 않는다.
    fun findProblem(candidate: MergeCandidate): MergeObstacle? = findGoalProblem(candidate) ?: findPullRequestProblem(candidate) ?: waitForCi(candidate) ?: findGitHubProblem(candidate)

    // 지금 commit을 끝까지 리뷰한 것. 그만뒀거나 취소한 것은 리뷰하지 않은 것이다. 규칙에서 리뷰할 에이전트를 바꾸면 다시 리뷰한다.
    fun findReview(candidate: MergeCandidate, fixes: List<TaskFix>): TaskFix? =
        fixes.lastOrNull { it.headCommit == candidate.head && it.result in REVIEWED && (it.cause as? FixCause.MergeReview)?.reviewer == candidate.policy.reviewer }

    // 고칠 것이 있어도 서버가 고치게 할 수 있으면(mayFix) null이다.
    fun findReviewProblem(candidate: MergeCandidate, review: TaskFix?, fixes: List<TaskFix>): MergeObstacle? = when {
        review == null || review.result == FixResult.APPROVED || mayFix(review, fixes) -> null
        review.result == FixResult.RETURNED -> {
            val tried: String = if (fixes.sinceRequest().any { it.isFindings }) " 지적한 것을 한 번 고치게 한 뒤입니다." else ""
            MergeObstacle.Hold("리뷰한 에이전트(${candidate.policy.reviewer})가 고칠 것이 있다고 했습니다.$tried", review.report)
        }
        review.isReviewUnfinished -> MergeObstacle.Hold("병합 전 리뷰를 끝내지 못했습니다.", review.report)
        else -> MergeObstacle.Hold("리뷰한 에이전트(${candidate.policy.reviewer})가 병합해도 된다고 하지 않았습니다.", review.report)
    }

    // 리뷰어가 적은 것을 서버가 고치게 해도 되는지. 한 번만 한다. 되풀이하면 통과할 때까지 고치는 셈이 된다. 사람이 새로 시켰으면 그 뒤의 리뷰부터 다시 한 번이다.
    // 금액을 다 썼으면 고치기 시작해도 작업이 실패로 끝나, 리뷰한 글과 함께 사람에게 넘기는 것이 낫다.
    fun mayFix(review: TaskFix, fixes: List<TaskFix>): Boolean {
        if (review.result != FixResult.RETURNED || fixPolicy.maxFixes == 0) return false
        val recent: List<TaskFix> = fixes.sinceRequest()
        return recent.any { it.number == review.number } && recent.none { it.isFindings } && !budgetOf(review.taskId).isSpent
    }

    // 고치기를 시작할 수 없는 이유.
    fun findFixProblem(candidate: MergeCandidate): MergeObstacle? = with(candidate) {
        if (task.goalId != null && goalGate.findHold(task.goalId) != null) MergeObstacle.Wait(GOAL_SPENT, first = false, needsPerson = true) else null
    }

    // 그만둔 것은 고친 것이 아니다.
    private val TaskFix.isFindings: Boolean get() = cause is FixCause.Findings && result != FixResult.DROPPED

    private fun budgetOf(id: TaskId) = TaskBudget(taskBudgetPolicy.limitUsd, taskAttemptRepository.sumCosts(id))

    // 바뀐 파일과 사람이 남긴 것을 GitHub에서 읽어 본다.
    fun findContentProblem(candidate: MergeCandidate, fixes: List<TaskFix>): MergeObstacle? = with(candidate) {
        val files: List<ChangedFile> = pullRequests.findFiles(repository, number)
        AutoMergeRules(policy).findProblem(files)?.let { return MergeObstacle.Hold(it) }
        findRemark(this, fixes)?.let { return it }
        // 사람이 충돌을 풀어 합친 commit에는 손으로 고친 것이 들어 있을 수 있다.
        return if (pullRequests.countPersonMerges(repository, number) > 0) MergeObstacle.Hold("사람이 기준 브랜치를 합쳤습니다.") else null
    }

    fun compareToBase(candidate: MergeCandidate): BaseComparison = with(candidate) { pullRequests.compareToBase(repository, task.baseBranch, head) }

    fun findBaseProblem(candidate: MergeCandidate, base: BaseComparison): MergeObstacle? = when (ciRuns.readPushStatus(candidate.repository, candidate.task.baseBranch, base.baseCommit)) {
        CiStatus.RUNNING -> MergeObstacle.Wait("기준 브랜치의 CI가 끝나기를 기다립니다.", first = true)
        CiStatus.FAILED -> MergeObstacle.Wait(AutoMergeState.BASE_FAILED, first = true, needsPerson = true)
        CiStatus.PASSED, CiStatus.STOPPED -> null
        // 방금 병합한 commit의 CI가 아직 시작하지 않았을 수 있다. 실패할 것 위에 하나를 더 얹지 않는다.
        null -> if (autoMergeRepository.isWatching(candidate.projectId, Instant.now(clock).minus(BASE_CI_START_LIMIT))) MergeObstacle.Wait("기준 브랜치의 CI가 시작되기를 기다립니다.", first = true) else null
    }

    // 리뷰를 시작할 수 없는 이유. 규칙에 리뷰할 에이전트가 아직 없으면(미리보기) 켤 때 새로 만드므로 에이전트는 보지 않는다.
    fun findReviewerProblem(candidate: MergeCandidate, fixes: List<TaskFix>): MergeObstacle? = with(candidate) {
        policy.reviewer?.let { reviewer ->
            if (agentReader.findForTask(reviewer) == null) return MergeObstacle.Hold("리뷰할 에이전트($reviewer)가 등록되어 있지 않습니다.")
            val reviews: Set<Int> = fixes.filter { it.cause is FixCause.MergeReview }.map { it.number }.toSet()
            // 작업을 맡길 때 다른 에이전트를 골랐거나, 이어 맡은(fallback) 에이전트일 수 있다.
            if (taskReader.readHistory(task.id).attempts.any { it.fixNumber !in reviews && it.agentName == reviewer }) return MergeObstacle.Hold("리뷰할 에이전트($reviewer)가 이 PR의 코드를 썼습니다.")
        }
        findFixProblem(this)?.let { return it }
        val budget: TaskBudget = budgetOf(task.id)
        return if (budget.isSpent) MergeObstacle.Hold("${budget.description} 리뷰를 시작하지 않습니다.") else null
    }

    private fun findGoalProblem(candidate: MergeCandidate): MergeObstacle? = with(candidate) {
        // Goal이 끝난 뒤 다시 맡겨 거기서 빠진 작업(TaskRetrier)이다. 그대로 두면 병합할 자리를 쥐고 있어 다음 Goal의 PR이 모두 기다린다.
        if (policy.goalOnly && task.goalId == null) return MergeObstacle.Hold(LEFT_GOAL)
        when (task.goalId?.let { goalGate.findStop(it) }) {
            // 서버가 닫은 뒤에 사람이 다시 열었다. 닫는 동안에는 REVISING이다.
            null -> if (goalGate.isWithdrawn(task)) MergeObstacle.Hold("목표의 지시가 바뀌어 하지 않기로 한 일입니다. 필요하면 직접 병합합니다.") else null
            GoalHold.ENDED -> MergeObstacle.Hold("이 PR이 속한 목표가 끝났거나 멈췄습니다.")
            // 상한에 닿은 것은 계속하라고 하면 이어 간다. 자리는 내준다.
            GoalHold.LIMITED -> MergeObstacle.Wait(GOAL_LIMITED, first = false, needsPerson = true)
            GoalHold.REVISING -> MergeObstacle.Wait("목표의 지시가 바뀌어, 이어 갈지 정하기를 기다립니다.", first = false)
        }
    }

    private fun findPullRequestProblem(candidate: MergeCandidate): MergeObstacle? = with(candidate) {
        when {
            now.isDraft -> MergeObstacle.Hold("초안(draft) PR입니다.")
            now.baseBranch != task.baseBranch -> MergeObstacle.Hold("PR의 기준 브랜치가 작업을 맡길 때와 다릅니다.")
            pullRequest.personCommits > 0 -> MergeObstacle.Hold("사람이 커밋을 더했습니다.")
            pullRequest.conflicted -> MergeObstacle.Hold(AutoMergeState.CONFLICTED)
            else -> null
        }
    }

    // CI를 통과했으면 null이다.
    private fun waitForCi(candidate: MergeCandidate): MergeObstacle? = with(candidate) {
        // 기준 branch를 합치고 CI를 기다리는 사이에 다른 PR이 먼저 병합되지 않게 자리를 지킨다.
        val wasFirst: Boolean = last?.status == AutoMergeStatus.ACTIVE
        when (pullRequest.ciStatus) {
            CiStatus.PASSED -> null
            CiStatus.RUNNING -> MergeObstacle.Wait("CI가 끝나기를 기다립니다.", wasFirst)
            // 고치기를 시작했거나 사람을 기다린다(CiFixStarter).
            CiStatus.FAILED -> MergeObstacle.Wait(CI_FAILED, first = false, needsPerson = true)
            CiStatus.STOPPED -> MergeObstacle.Hold("CI가 취소됐거나 사람의 승인을 기다립니다.")
            null -> if (isOlderThan(this, CI_START_LIMIT)) MergeObstacle.Hold("CI가 돌지 않습니다. GitHub Actions의 CI를 통과한 PR만 스스로 병합합니다.") else MergeObstacle.Wait("CI가 시작되기를 기다립니다.", wasFirst)
        }
    }

    private fun findGitHubProblem(candidate: MergeCandidate): MergeObstacle? = when (candidate.now.mergeability) {
        Mergeability.BLOCKED -> waitOrHold(candidate, "저장소의 보호 규칙이 병합을 막고 있습니다. 필요한 승인이나 검사를 GitHub에서 확인합니다.")
        Mergeability.UNSTABLE -> waitOrHold(candidate, "GitHub Actions 말고도 통과하지 못한 검사가 있습니다.")
        Mergeability.UNKNOWN -> MergeObstacle.Wait("병합할 수 있는지 GitHub가 계산하고 있습니다.", first = false)
        Mergeability.READY -> null
    }

    // 다른 검사가 아직 돌고 있을 수 있다. 기다려도 그대로면 넘긴다.
    private fun waitOrHold(candidate: MergeCandidate, problem: String): MergeObstacle =
        if (isOlderThan(candidate, CI_START_LIMIT)) MergeObstacle.Hold(problem) else MergeObstacle.Wait("다른 검사가 끝나기를 기다립니다.", candidate.last?.status == AutoMergeStatus.ACTIVE)

    private fun isOlderThan(candidate: MergeCandidate, limit: Duration): Boolean = candidate.headSince?.isBefore(Instant.now(clock).minus(limit)) == true

    // 사람이 의견을 남겼으면 읽고 판단하는 것도 사람이다. "/ade"로 시켜 이미 한 것과 서버가 물어 받은 답까지는 끝난 대화다. 받지 않은 답은 남은 의견이다.
    private fun findRemark(candidate: MergeCandidate, fixes: List<TaskFix>): MergeObstacle? {
        val handled: Set<String> = fixes.filter { it.result != FixResult.DROPPED }.flatMap { (it.cause as? FixCause.ReviewRequest)?.remarks.orEmpty() }.map { Remark.keyOf(it) }.toSet()
        val remarks: List<Remark> = pullRequestComments.findAll(candidate.repository, candidate.number)
        val inquiries: List<Inquiry> = inquiryRepository.findAll(candidate.repository, candidate.number)
        val open: Remark = remarks.firstOrNull {
            it.author.trusted && !it.isFromServer && it.key !in handled && !(it.isRequest && it.text.isEmpty()) && (InquiryRemark.of(it, inquiries) as? InquiryRemark.Closed)?.isSame != true
        } ?: return null
        return MergeObstacle.Hold("사람이 남긴 의견이 있습니다: ${open.url}")
    }

    companion object {
        // Goal이 이 이유를 보고 다음에 할 것을 고른다(GoalProgressReader).
        const val GOAL_LIMITED = "이 PR이 속한 목표가 상한에 닿아 더 할지 답을 기다립니다."
        const val GOAL_SPENT = "이 PR이 속한 목표에 리뷰할 금액이 남지 않았습니다."
        const val CI_FAILED = "CI가 실패했습니다."
        private const val LEFT_GOAL = "끝난 목표의 작업을 다시 맡겨 목표에서 빠졌습니다. 이 프로젝트에서는 목표의 PR만 스스로 병합합니다."
        private val REVIEWED: Set<FixResult> = setOf(FixResult.APPROVED, FixResult.RETURNED, FixResult.HELD)

        // push한 뒤 이만큼 지나도 CI가 없으면 CI가 없는 저장소로 본다. 다른 검사도 이만큼만 기다린다.
        private val CI_START_LIMIT: Duration = Duration.ofMinutes(30)

        // 기준 branch에는 CI가 없는 저장소가 많아 짧게 기다린다.
        private val BASE_CI_START_LIMIT: Duration = Duration.ofMinutes(10)
    }
}

// 스스로 병합할지 볼 PR.
class MergeCandidate(
    val task: Task,
    val projectId: ProjectId,
    val pullRequest: PullRequest,
    // 방금 GitHub에서 읽은 것.
    val now: PullRequestSnapshot,
    val policy: AutoMergePolicy,
    // 전에 본 결과. 처음이면 없다.
    val last: AutoMergeState?,
) {
    val head: String = now.headCommit
    val repository: RepositoryRef = task.repository
    val number: Int = pullRequest.number

    // 지금의 마지막 commit을 처음 본 때. 처음 보는 commit이면 없다.
    val headSince: Instant? = last?.takeIf { it.headCommit == head }?.headSince
}

// 지금 스스로 병합하지 않는 이유.
sealed interface MergeObstacle {
    val reason: String

    // 사람에게 넘긴다. detail은 댓글에만 적는다.
    class Hold(override val reason: String, val detail: String? = null) : MergeObstacle

    // 다음에 다시 본다. first면 이 프로젝트에서 이 PR이 먼저다. needsPerson이면 기다려도 저절로 풀리지 않는다.
    class Wait(override val reason: String, val first: Boolean, val needsPerson: Boolean = false) : MergeObstacle
}
