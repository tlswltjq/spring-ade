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
// 최종 결정권자가 Approve했으면(MergeCandidate.approval) 그것으로 풀리는 이유(ApprovalScope)로는 막지 않는다.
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
    // 아직 리뷰할 때가 아닌 까닭. 이미 읽은 것만으로 본다.
    fun findUnready(candidate: MergeCandidate): MergeObstacle? = findGoalProblem(candidate) ?: findPullRequestProblem(candidate) ?: waitForCi(candidate)

    // 리뷰를 통과해도 사람이 병합할 까닭. 그래도 리뷰는 한다. 누가 병합하든 같은 기준으로 검사하고, 사람은 판정을 보고 정한다.
    // Hold가 아니면 다른 검사가 끝나기를 기다린다.
    fun findManual(candidate: MergeCandidate, fixes: List<TaskFix>, files: () -> List<ChangedFile>): MergeObstacle? = with(candidate) {
        val noCi = MergeObstacle.Hold("$NO_CI GitHub Actions의 CI를 통과한 PR만 자동 병합합니다.", approval = ApprovalScope.AFTER_NOTICE)
        when {
            // 병합하기 전에 사람이 볼 파일이 있으면 함께 알린다.
            mode == ReviewMode.REVIEW -> MergeObstacle.Hold(listOfNotNull(if (policy.mode == ReviewMode.MERGE) JUDGED_OUTSIDE_GOAL else JUDGED, NO_CI.takeIf { pullRequest.ciStatus == null }, AutoMergeRules(policy).findBlocker(files())).joinToString(" "))
            pullRequest.ciStatus == null && !isSettled(noCi) -> noCi
            // 다른 검사가 막아 사람에게 넘길 때만 까닭을 찾으려고 GitHub를 한 번 더 부른다.
            else -> findGitHubProblem(this) ?: findRemark(this, fixes) ?:
                (AutoMergeRules(policy).findBlocker(files()) ?: findTouched(this) ?: AutoMergeRules(policy).findOutOfScope(files())?.reason)
                    ?.let { MergeObstacle.Hold(it, approval = ApprovalScope.ANYTIME) }?.takeUnless { isSettled(it) }
        }
    }

    // 지금 commit에서 볼 마지막 리뷰. 끝내지 못한 것을 다시 할 때가 됐으면 null이다. isDeep이면 깊은 리뷰만, 아니면 첫 리뷰만 찾는다. 넘기거나 지적한 것은 어느 쪽이든 찾는다.
    // manual은 findManual이다. 필요할 때만 부른다.
    fun findReview(candidate: MergeCandidate, fixes: List<TaskFix>, isDeep: Boolean = false, manual: () -> MergeObstacle?): TaskFix? {
        val reviews: List<TaskFix> = findReviews(candidate, fixes, isDeep)
        // 다시 리뷰해 통과해도 사람이 병합할 PR이면, 통과한 뒤에 댓글로 물을 때마다 다시 리뷰하지 않는다. 그 뒤에 끝내지 못한 리뷰가 있으면 통과한 것으로 알리지 않는다.
        if (reviews.all { it.isReviewUnfinished }) {
            findPassed(candidate, fixes, isDeep)
                ?.takeIf { passed -> reviews.none { it.number > passed.number && it.isDeepReview == isDeep } && (findGradeOutOfScope(candidate, passed) != null || manual() is MergeObstacle.Hold) }
                ?.let { return it }
        }
        return reviews.lastOrNull()?.takeUnless { mayRepeat(reviews) && it.finishedAt?.isBefore(Instant.now(clock).minus(REVIEW_AGAIN_DELAY)) == true }
    }

    // review는 findReview가 준 것이다. 고칠 것이 있어도 서버가 고치게 할 수 있으면 null이다.
    fun findReviewProblem(candidate: MergeCandidate, review: TaskFix?, fixes: List<TaskFix>, files: () -> List<ChangedFile>): MergeObstacle? =
        findStop(candidate, fixes)?.takeUnless { candidate.isSettled(it) } ?: findReviewObstacle(candidate, review, fixes, files)?.takeUnless { candidate.isSettled(it) }

    // 실패했거나 취소한 작업의 PR을 이어서 봐도 되는지. 사람의 차례라, 최종 결정권자가 지금의 코드에 Approve했을 때만이다. 사람이 취소했거나 그만뒀으면 그 뒤에 Approve했을 때만이다. 그만둔 것을 다시 맡겨 또 실패했어도 그렇다.
    fun isTakenUp(candidate: MergeCandidate): Boolean = with(candidate) {
        val approvedAt: Instant = approval?.review?.writtenAt ?: return false
        listOfNotNull(task.updatedAt.takeUnless { task.status == TaskStatus.FAILED }, last?.closedAt).all { approvedAt.isAfter(it) }
    }

    // Approve해 이어서 리뷰하면 작업의 상태에는 실패했거나 취소한 것이 남지 않는다. 그사이 Approve를 취소했으면 다시 사람의 차례다. 그 뒤에 사람이 시킨 일을 끝냈으면 풀린 것이다.
    private fun findStop(candidate: MergeCandidate, fixes: List<TaskFix>): MergeObstacle? {
        if (candidate.task.status != TaskStatus.PR_OPENED) return null
        return if (findStopped(fixes).isNotEmpty()) MergeObstacle.Hold("이전 작업이 실패했거나 취소된 PR이라 자동으로 병합하지 않습니다.", approval = ApprovalScope.ANYTIME) else null
    }

    // 실패했거나 취소한 고치기 가운데, 그 뒤에 사람이 시킨 일을 끝낸 적이 없는 것.
    private fun findStopped(fixes: List<TaskFix>): List<TaskFix> =
        fixes.takeLastWhile { it.cause !is FixCause.ReviewRequest || it.result == null || it.result == FixResult.DROPPED }.filter { it.result == null }

    // 리뷰가 고칠 것을 적었지만 서버가 고치지 않고 사람에게 넘겼고, 최종 결정권자가 그것을 보고도 Approve했는지.
    fun isFindingAccepted(candidate: MergeCandidate, review: TaskFix, fixes: List<TaskFix>): Boolean = review.result == FixResult.RETURNED && findReviewObstacle(candidate, review, fixes) { findFiles(candidate) }?.let { candidate.isSettled(it) } == true

    private fun findReviewObstacle(candidate: MergeCandidate, review: TaskFix?, fixes: List<TaskFix>, files: () -> List<ChangedFile>): MergeObstacle? = when {
        review == null -> null
        review.isReviewPassed -> (findGradeProblem(review) ?: findScopeProblem(candidate, review, files))?.let { problem ->
            MergeObstacle.Hold(listOfNotNull(problem, AutoMergeRules(candidate.policy).findBlocker(files()), "내용을 확인한 뒤 직접 병합해 주세요.").joinToString(" "), review, ApprovalScope.ANYTIME)
        }
        review.result == FixResult.RETURNED ->
            findUnfixable(candidate, review, fixes)?.let { MergeObstacle.Hold("리뷰한 에이전트(${candidate.policy.reviewer})가 수정이 필요하다고 판단했습니다. $it", review, ApprovalScope.AFTER_NOTICE, review.finishedAt) }
        // 기다리는 동안 자리는 다른 PR에 내준다.
        mayRepeat(findReviews(candidate, fixes, review.isDeepReview)) -> MergeObstacle.Wait("${nameOf(review)}를 완료하지 못했습니다. 잠시 뒤 다시 리뷰합니다.", first = false)
        review.isReviewUnfinished -> MergeObstacle.Hold("${nameOf(review)}를 완료하지 못했습니다.", review, ApprovalScope.AFTER_NOTICE, review.finishedAt)
        else -> MergeObstacle.Hold("리뷰한 에이전트(${candidate.policy.reviewer})가 병합 가능하다고 판정하지 않았습니다.", review, ApprovalScope.AFTER_NOTICE, review.finishedAt)
    }

    private fun nameOf(review: TaskFix): String = if (review.isDeepReview) "심층 리뷰" else "병합 전 리뷰"

    // 코드가 맞아도 그렇게 바꾸기로 하는 것은 사람이 정할 등급이면 그 까닭. 목표나 `ade` 라벨로 맡긴 것은 시작을 승인한 것이고, 병합은 따로 승인한다.
    fun findGradeProblem(review: TaskFix): String? = review.grade?.takeIf { it.needsPerson }?.let { "등급이 ${it.description}입니다. 이 방향으로 변경할지는 담당자가 결정해야 합니다." }

    // 통과한 PR이 사람의 승인 없이 병합할 범위(AutoMergePolicy.scope)를 벗어난 까닭.
    private fun findScopeProblem(candidate: MergeCandidate, review: TaskFix, files: () -> List<ChangedFile>): String? = with(AutoMergeRules(candidate.policy)) {
        if (candidate.mode != ReviewMode.MERGE) null else findGradeOutOfScope(candidate, review) ?: findOutOfScope(files())?.reason
    }

    private fun findGradeOutOfScope(candidate: MergeCandidate, review: TaskFix): String? = AutoMergeRules(candidate.policy).findOutOfScope(review.grade)

    // 리뷰어가 적은 것을 서버가 고치게 하지 않는 이유. 고쳐도 되면 null이다.
    // 한 번만 한다. 되풀이하면 통과할 때까지 고치는 셈이 된다. 사람이 새로 시켜 고쳤으면 그 뒤의 리뷰부터 다시 한 번이다.
    private fun findUnfixable(candidate: MergeCandidate, review: TaskFix, fixes: List<TaskFix>): String? {
        val recent: List<TaskFix> = fixes.afterRequestedChange()
        return when {
            recent.any { it.cause is FixCause.Findings && it.result != FixResult.DROPPED } -> "지적 사항 수정을 이미 한 번 시도했습니다."
            fixPolicy.maxFixes == 0 -> "자동으로 수정하지 않도록 설정되어 있습니다(max-fixes)."
            // 바꾼 것 없이 끝났어도 "병합하지 말고 기다려 줘"처럼 멈추라는 말일 수 있다.
            fixes.any { it.number > review.number && it.isRequested } -> "리뷰 이후 댓글로 요청한 작업이 있어 자동으로 수정하지 않습니다. 수정을 맡기려면 PR에 `/ade 지적 사항을 수정해 줘`라고 댓글을 작성해 주세요."
            // 충돌을 풀어 다시 리뷰했어도, 사람이 정할 것이 있다고 한 PR을 사람 없이 병합하지 않는다.
            recent.any { it.isReviewHeld } -> "이전 리뷰에서 담당자 확인을 요청한 PR이라 자동으로 수정하지 않습니다."
            // 고치기 시작해도 작업이 실패로 끝난다.
            // Approve한 변경을 고치면 최종 결정권자가 보지 않은 코드가 된다. 맨 뒤에 둔다. 먼저 보면 다른 이유로 이미 넘긴 PR이 Approve한 뒤에 새 이유로 또 넘어간다.
            else -> budgetOf(review.taskId).takeIf { budget -> budget.isSpent }?.let { "${it.description} 자동으로 수정하지 않습니다." }
                ?: candidate.approval?.let { "최종 결정권자가 이미 Approve한 변경이라 자동으로 수정하지 않습니다." }
                ?: (findTouched(candidate) ?: findRemark(candidate, fixes)?.reason)?.let { "자동으로 수정하지 않습니다. $it" }
        }
    }

    // 고치기를 시작할 수 없는 이유.
    fun findFixProblem(candidate: MergeCandidate): MergeObstacle? = with(candidate) {
        if (task.goalId != null && goalGate.findHold(task.goalId) != null) MergeObstacle.Wait(GOAL_SPENT, first = false, needsPerson = true) else null
    }

    private fun budgetOf(id: TaskId) = TaskBudget(taskBudgetPolicy.limitUsd, taskAttemptRepository.sumCosts(id))

    // 그만뒀거나 취소한 것은 리뷰하지 않은 것이다. 규칙에서 리뷰할 에이전트를 바꾸면 다시 리뷰한다.
    // 리뷰어의 답은 그 commit의 것만 치고, 있으면 그것만 본다. 넘기거나 지적한 것은 언제 것이든 친다. 고친 뒤에 사람이 그 commit으로 되돌렸어도 다시 묻지 않는다.
    // 통과시킨 것은 그 뒤에 코드를 고치거나 다른 리뷰가 넘기거나 지적한 적이 없을 때만 친다. 되돌린 commit이면 고친 까닭이 그대로 남아 있다. 사람이 시킨 것이 있어도 다시 리뷰한다. 바꾼 것 없이 끝났어도 "병합하지 말고 기다려 줘"일 수 있어, 그 말을 리뷰어에게 보인다.
    // 등급을 매기기 전의 통과도 다시 리뷰한다.
    // 끝내지 못한 것은 서버가 기준 branch를 합쳐 commit이 바뀌어도, 첫 리뷰에서 깊은 리뷰로 넘어가도 이어 센다. 새로 세면 가끔 실패하는 PR이 언젠가 한 번 통과해 병합된다.
    // 사람이 commit을 더했으면 지금과 같은 변경의 것만 센다. 이어 세면 새 코드를 한 번도 리뷰하지 않고, 앞의 commit에서 끝내지 못했다고 알린 것만으로 Approve를 받는다.
    private fun findReviews(candidate: MergeCandidate, fixes: List<TaskFix>, isDeep: Boolean): List<TaskFix> {
        val recent: List<TaskFix> = fixes.afterLastChange()
        fun isCurrent(fix: TaskFix): Boolean = isSameChange(candidate, fix, recent)
        val held: TaskFix? = fixes.lastOrNull { isReview(it, candidate) && (it.isReviewHeld || it.result == FixResult.RETURNED) && isCurrent(it) }
        val answered: TaskFix? = held ?: recent.takeLastWhile { !it.isReviewHeld && it.result != FixResult.RETURNED && !it.isRequested }.lastOrNull { isReview(it, candidate) && it.isDeepReview == isDeep && it.result == FixResult.APPROVED && it.grade != null && isCurrent(it) }
        return answered?.let { listOf(it) } ?: recent.filter { isReview(it, candidate) && it.isReviewUnfinished && (candidate.pullRequest.personCommits == 0 || isCurrent(it)) }
    }

    // 지금과 같은 변경을 리뷰한 것인지. ADE가 연 PR은 최종 결정권자가 Approve한 뒤에만 기준 branch를 합치기 전의 commit도 친다. Approve하지 않았으면 합칠 때마다 다시 리뷰한다. recent는 마지막으로 코드를 고친 뒤의 것이다. commit이 같거나 그 뒤에 고쳤으면 GitHub에 묻지 않는다.
    private fun isSameChange(candidate: MergeCandidate, fix: TaskFix, recent: List<TaskFix>): Boolean =
        fix.headCommit == candidate.head || fix.headCommit in candidate.earlierHeads || (fix in recent && candidate.approval?.isSameChange(fix.headCommit) == true)

    private fun findPassed(candidate: MergeCandidate, fixes: List<TaskFix>, isDeep: Boolean): TaskFix? = fixes.afterLastChange().takeLastWhile { !it.isReviewHeld && it.result != FixResult.RETURNED }
        .lastOrNull { isReview(it, candidate) && it.isDeepReview == isDeep && it.result == FixResult.APPROVED && it.grade != null && it.headCommit == candidate.head }

    private fun isReview(fix: TaskFix, candidate: MergeCandidate): Boolean = fix.result in REVIEWED && (fix.cause as? FixCause.MergeReview)?.reviewer == candidate.policy.reviewer

    // 테스트가 가끔 실패하거나 agent가 답하지 않은 것은 commit의 잘못이 아닐 수 있어 한 번만 더 한다. 리뷰어가 넘긴 것은 다시 묻지 않는다.
    private fun mayRepeat(reviews: List<TaskFix>): Boolean = reviews.count { it.isReviewUnfinished } == 1 && reviews.last().isReviewRepeatable

    fun findFiles(candidate: MergeCandidate): List<ChangedFile> = pullRequests.findFiles(candidate.repository, candidate.number)

    // 규칙에 걸렸지만 첫 리뷰 뒤의 깊은 리뷰까지 통과하면 되는 까닭. files는 findFiles가 준 것이다.
    // 최종 결정권자가 Approve했으면 깊은 리뷰를 새로 시작하지 않는다. 깊은 리뷰는 사람에게 보내기 전에 하는 것이다.
    // 이 변경에서 깊은 리뷰를 이미 시작했으면, 그사이 규칙을 고쳐 걸리지 않게 됐거나 Approve했어도 끝까지 한다. 끝내지 못했거나 넘긴 것을 잊고 첫 리뷰만으로 병합하지 않는다.
    fun findDoubt(candidate: MergeCandidate, fixes: List<TaskFix>, files: List<ChangedFile>): String? {
        val started: String? = fixes.lastOrNull { it.isDeepReview && it.result != FixResult.DROPPED && isSameChange(candidate, it, fixes.afterLastChange()) }?.let { it.cause as FixCause.MergeReview }?.takeIf { it.isAgainst(candidate.task) }?.deepFor
        return (AutoMergeRules(candidate.policy).findDoubt(files) ?: started)?.takeIf { started != null || candidate.approval == null }
    }

    // 사람이 손댄 PR이면 그 까닭. 사람이 보고 있는 것이라 서버가 코드를 고치거나 병합하지 않는다.
    private fun findTouched(candidate: MergeCandidate): String? = with(candidate) {
        if (pullRequest.personCommits > 0) return "사람이 직접 커밋을 추가했습니다."
        // 사람이 충돌을 풀어 합친 commit에는 손으로 고친 것이 들어 있을 수 있다.
        return if (pullRequests.countPersonMerges(repository, number) > 0) "사람이 기준 브랜치를 PR에 직접 병합했습니다." else null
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
            if (agentReader.findForTask(reviewer) == null) return MergeObstacle.Hold("리뷰할 에이전트($reviewer)가 등록되어 있지 않습니다.", approval = ApprovalScope.AFTER_NOTICE)
            val reviews: Set<Int> = fixes.filter { it.cause is FixCause.MergeReview }.map { it.number }.toSet()
            // 작업을 맡길 때 다른 에이전트를 골랐거나, 이어 맡은(fallback) 에이전트일 수 있다.
            if (taskReader.readHistory(task.id).attempts.any { it.fixNumber !in reviews && it.agentName == reviewer }) return MergeObstacle.Hold("리뷰할 에이전트($reviewer)가 이 PR의 코드를 작성했습니다.", approval = ApprovalScope.AFTER_NOTICE)
        }
        findFixProblem(this)?.let { return it }
        val budget: TaskBudget = budgetOf(task.id)
        return if (budget.isSpent) MergeObstacle.Hold("${budget.description} 리뷰를 시작하지 않습니다.", approval = ApprovalScope.AFTER_NOTICE) else null
    }

    // 리뷰할 수 없다고 알렸고, 최종 결정권자가 그것을 보고도 Approve했는지.
    fun isUnreviewedAccepted(candidate: MergeCandidate, fixes: List<TaskFix>): Boolean = findReviewerProblem(candidate, fixes)?.let { candidate.isSettled(it) } == true

    private fun findGoalProblem(candidate: MergeCandidate): MergeObstacle? = with(candidate) {
        when (task.goalId?.let { goalGate.findStop(it) }) {
            // 서버가 닫은 뒤에 사람이 다시 열었다. 닫는 동안에는 REVISING이다.
            null -> if (goalGate.isWithdrawn(task)) MergeObstacle.Hold("목표의 지시가 변경되어 진행하지 않기로 한 작업입니다. 필요하면 직접 병합해 주세요.") else null
            GoalHold.ENDED -> MergeObstacle.Hold("이 PR이 속한 목표가 완료되거나 중단됐습니다.")
            // 상한에 닿은 것은 계속하라고 하면 이어 간다. 자리는 내준다.
            GoalHold.LIMITED -> MergeObstacle.Wait(GOAL_LIMITED, first = false, needsPerson = true)
            GoalHold.REVISING -> MergeObstacle.Wait("목표의 지시가 바뀌어, 이어 갈지 정하기를 기다립니다.", first = false)
        }
    }

    private fun findPullRequestProblem(candidate: MergeCandidate): MergeObstacle? = with(candidate) {
        when {
            now.isDraft -> MergeObstacle.Hold("초안(draft) PR입니다.")
            now.baseBranch != task.baseBranch -> MergeObstacle.Hold("PR의 기준 브랜치가 작업을 맡길 때와 다릅니다.")
            pullRequest.conflicted -> MergeObstacle.Hold(AutoMergeState.CONFLICTED)
            else -> null
        }
    }

    // CI를 통과했으면 null이다. CI가 없는 저장소의 PR도 리뷰는 한다.
    private fun waitForCi(candidate: MergeCandidate): MergeObstacle? = with(candidate) {
        // 기준 branch를 합치고 CI를 기다리는 사이에 다른 PR이 먼저 병합되지 않게 자리를 지킨다.
        val wasFirst: Boolean = isFirst
        when (pullRequest.ciStatus) {
            CiStatus.PASSED -> null
            CiStatus.RUNNING -> MergeObstacle.Wait("CI가 끝나기를 기다립니다.", wasFirst)
            // 고치기를 시작했거나 사람을 기다린다(CiFixStarter).
            CiStatus.FAILED -> MergeObstacle.Wait(CI_FAILED, first = false, needsPerson = true)
            CiStatus.STOPPED -> MergeObstacle.Hold("CI가 취소됐거나 사람의 승인을 기다립니다. GitHub에서 그 실행을 다시 돌리거나(Re-run) 승인해 통과하면 이어서 봅니다.")
            null -> if (isOlderThan(this, CI_START_LIMIT)) null else MergeObstacle.Wait("CI가 시작되기를 기다립니다.", wasFirst)
        }
    }

    // GitHub가 병합할 수 있다고 하지 않는 까닭.
    fun findGitHubProblem(candidate: MergeCandidate): MergeObstacle? = when (candidate.now.mergeability) {
        Mergeability.BLOCKED -> waitOrHold(candidate) { "저장소의 보호 규칙이 병합을 막고 있습니다. 필요한 승인이나 검사를 GitHub에서 확인해 주세요." }
        Mergeability.UNSTABLE -> waitOrHold(candidate) { if (ciRuns.hasReplacedRun(candidate.repository, candidate.head)) CANCELED_RUN_LEFT else "GitHub Actions 외에 통과하지 못한 검사가 있습니다." }
        Mergeability.UNKNOWN -> MergeObstacle.Wait("병합할 수 있는지 GitHub가 계산하고 있습니다.", first = false)
        Mergeability.READY -> null
    }

    // 다른 검사가 아직 돌고 있을 수 있다. 기다려도 그대로면 넘긴다.
    private fun waitOrHold(candidate: MergeCandidate, findProblem: () -> String): MergeObstacle =
        if (isOlderThan(candidate, CI_START_LIMIT)) MergeObstacle.Hold(findProblem()) else MergeObstacle.Wait("다른 검사가 끝나기를 기다립니다.", candidate.isFirst)

    private fun isOlderThan(candidate: MergeCandidate, limit: Duration): Boolean = candidate.headSince?.isBefore(Instant.now(clock).minus(limit)) == true

    // 사람이 의견을 남겼으면 읽고 판단하는 것도 사람이다. "/ade"로 시켜 이미 한 것과 서버가 물어 받은 답까지는 끝난 대화다. 받지 않은 답은 남은 의견이다.
    // 시켰지만 실패했거나 취소한 것은 끝나지 않았다. Approve한 뒤에 더 시킨 일이 실패했는데 그 일 없이 병합하지 않는다.
    // Request changes는 그것을 보고 고친 commit을 더했을 때만 끝난다. 답만 했으면 남아 있다. 최종 결정권자가 Approve했으면 그 앞의 것은 모두 읽은 것이다.
    private fun findRemark(candidate: MergeCandidate, fixes: List<TaskFix>): MergeObstacle? {
        fun remarksOf(fixes: List<TaskFix>): Set<String> = fixes.flatMap { (it.cause as? FixCause.ReviewRequest)?.remarks.orEmpty() }.map { Remark.keyOf(it) }.toSet()
        val handled: Set<String> = remarksOf(fixes.filter { it.result != FixResult.DROPPED } - findStopped(fixes).toSet())
        val changed: Set<String> = remarksOf(fixes.filter { it.result == FixResult.PUSHED })
        val talk: PullRequestTalk = pullRequestComments.read(candidate.repository, candidate.number)
        val inquiries: List<Inquiry> = inquiryRepository.findAll(candidate.repository, candidate.number)
        val rejections: List<Remark> = talk.verdicts.filter { it.verdict == ReviewState.CHANGES_REQUESTED && it.author.trusted && it.key !in changed }
        val open: List<Remark> = rejections + (talk.remarks - rejections.toSet()).filter {
            it.author.trusted && !it.isFromServer && it.key !in handled && !(it.isRequest && it.text.isEmpty()) && (InquiryRemark.of(it, inquiries) as? InquiryRemark.Closed)?.isSame != true
        }
        if (open.isEmpty()) return null
        val left: Remark = open.firstOrNull { !it.isBefore(candidate.approval?.review?.writtenAt) } ?: return null
        return MergeObstacle.Hold(if (left in rejections) "${left.author.login}가 변경을 요청했습니다(Request changes): ${left.url}" else "사람이 남긴 의견이 있습니다: ${left.url}", approval = ApprovalScope.ANYTIME)
    }

    companion object {
        // Goal이 이 이유를 보고 다음에 할 것을 고른다(GoalProgressReader).
        const val GOAL_LIMITED = "이 PR이 속한 목표가 상한에 도달해 계속 진행할지 답변을 기다립니다."
        const val GOAL_SPENT = "이 PR이 속한 목표의 남은 예산이 부족해 리뷰할 수 없습니다."
        const val CI_FAILED = "CI가 실패했습니다."
        private const val NO_CI = "실행된 CI가 없습니다."
        private const val JUDGED = "병합 가능하다고 판정했습니다. 병합은 직접 진행해야 합니다."
        private const val JUDGED_OUTSIDE_GOAL = "병합 가능하다고 판정했습니다. 이 프로젝트에서는 목표로 생성한 PR만 자동 병합하므로 병합은 직접 진행해야 합니다."

        // 그 실행을 다시 돌려 통과하면 풀린다. 다른 검사 때문일 수도 있지만 App의 권한으로는 가릴 수 없다.
        private const val CANCELED_RUN_LEFT = "취소된 이전 CI 실행이 남아 있어 GitHub가 통과로 처리하지 않습니다. GitHub에서 해당 CI를 다시 실행해 통과하면 이어서 진행합니다. " +
            "문제가 반복되면 push와 pull_request가 서로 취소하지 않도록 workflow의 concurrency 설정을 수정해 주세요. 그래도 해결되지 않으면 GitHub Actions 외에 통과하지 못한 검사가 있는지 확인해 주세요."
        private val REVIEWED: Set<FixResult> = setOf(FixResult.APPROVED, FixResult.ESCALATED, FixResult.RETURNED, FixResult.HELD)

        // 끝내지 못한 리뷰를 다시 하기까지 기다리는 시간. 잠깐 닿지 않던 것이 풀리기를 기다린다.
        private val REVIEW_AGAIN_DELAY: Duration = Duration.ofMinutes(5)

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
    // 마지막 commit이 기준 branch를 합치기만 한 것이면 그전의 commit들(AutoMergeState.earlierHeads). 밖에서 연 PR에만 있다.
    val earlierHeads: List<String> = emptyList(),
    // 지금의 변경을 병합할지 물은 것. ADE가 연 PR이면 최종 결정권자의 Approve로 병합하기로 정한 것이다.
    val question: Inquiry? = null,
    // ADE가 연 PR에만 있다.
    private val readApproval: (MergeCandidate) -> MergeApproval? = { null },
) {
    val head: String = now.headCommit

    // 지금의 변경을 처음 본 commit. 기준 branch를 합치기만 한 commit은 같은 변경이다.
    val change: String = earlierHeads.firstOrNull() ?: head
    val repository: RepositoryRef = task.repository

    // 이 PR을 어디까지 맡는지.
    val mode: ReviewMode = policy.modeOf(task)
    val number: Int = pullRequest.number

    // 지금의 마지막 commit을 처음 본 때. 처음 보는 commit이면 없다.
    val headSince: Instant? = last?.takeIf { it.headCommit == head }?.headSince

    // 이 commit의 병합을 처음 시키고 아직 답을 받지 못한 때. 시키지 않았으면 없다.
    val mergeSince: Instant? = last?.takeIf { it.headCommit == head && it.status == AutoMergeStatus.MERGING }?.updatedAt

    // 처음 물을 때 GitHub에서 읽는다.
    private val foundApproval: MergeApproval? by lazy { if (mode == ReviewMode.MERGE) readApproval(this) else null }

    // 최종 결정권자가 지금의 변경에 남긴 Approve. ADE가 연 PR에만 있다.
    val approval: MergeApproval? get() = foundApproval?.takeIf { it.isCurrent }

    // 최종 결정권자의 Approve로 풀린 이유인지. Approve로 풀 수 없는 것이면 GitHub에 묻지 않는다.
    fun isSettled(obstacle: MergeObstacle): Boolean = obstacle is MergeObstacle.Hold && obstacle.approval != ApprovalScope.NONE && approval?.settles(obstacle) == true

    // Approve했지만 이 이유는 풀지 못한 것. 앞의 변경에 했거나, 이 이유를 알리기 전에 했다.
    fun findUnusedApproval(obstacle: MergeObstacle.Hold): MergeApproval? = if (obstacle.approval == ApprovalScope.NONE || isSettled(obstacle)) null else foundApproval

    // 적어 둔 승인이 없는 것으로 본다.
    fun withoutQuestion() = MergeCandidate(task, projectId, pullRequest, now, policy, last, earlierHeads, question = null) { foundApproval }

    // 지금과 같은 변경을 보고 제출한 리뷰인지.
    fun isSameChange(review: Remark): Boolean = review.review?.commit?.let { it == head || it in earlierHeads } == true
    // 이 프로젝트에서 먼저 병합하려던 PR인지. 그사이 사람이 병합할 PR이 됐으면 차례를 내준다.
    val isFirst: Boolean = last?.status == AutoMergeStatus.ACTIVE && mode == ReviewMode.MERGE && pullRequest.personCommits == 0

    // 지금의 commit만으로 처음부터 본다.
    fun asNewChange() = MergeCandidate(task, projectId, pullRequest, now, policy, last)
}

// 지금 스스로 병합하지 않는 이유.
sealed interface MergeObstacle {
    val reason: String

    // 사람에게 넘긴다. review는 이 commit의 마지막 리뷰다. 댓글에 판정과 리뷰한 글을 적는다. 리뷰하지 못하고 넘기면 없다.
    class Hold(override val reason: String, val review: TaskFix? = null, val approval: ApprovalScope = ApprovalScope.NONE, val since: Instant? = null) : MergeObstacle

    // 다음에 다시 본다. first면 이 프로젝트에서 이 PR이 먼저다. needsPerson이면 기다려도 저절로 풀리지 않는다.
    class Wait(override val reason: String, val first: Boolean, val needsPerson: Boolean = false) : MergeObstacle
}
