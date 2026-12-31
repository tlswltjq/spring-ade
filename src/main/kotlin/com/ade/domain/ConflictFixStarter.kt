package com.ade.domain

import com.ade.ConditionalOnWorker
import com.ade.storage.AutoMergeRepository
import com.ade.storage.PullRequestRepository
import com.ade.storage.TaskFixRepository
import java.time.Clock
import java.time.Instant
import org.springframework.stereotype.Component

// 기준 branch와 충돌한 Goal의 PR을 풀기 시작한다. 같은 commit의 충돌은 한 번만 푼다.
// 서버가 병합할 PR이면 병합할 차례(AutoMergeStatus.ACTIVE)를 잡고 푼다. 푸는 사이에 다른 PR이 병합되면 또 충돌해, 여러 Goal이 같은 파일을 고칠 때 풀기만 되풀이하다 횟수를 다 쓴다.
// 다른 PR은 사람이 "/ade"로 시킬 때만 푼다(ReviewFixStarter). PR 하나를 병합할 때마다 남은 PR 수만큼 agent를 실행하게 되기 때문이다. Goal은 상한이 있고, 풀지 않으면 다음 이슈까지 멈춘다.
@Component
@ConditionalOnWorker
class ConflictFixStarter(
    private val taskFixRepository: TaskFixRepository,
    private val autoMergeRepository: AutoMergeRepository,
    private val pullRequestRepository: PullRequestRepository,
    private val findingsReporter: FindingsReporter,
    private val projectCatalog: ProjectCatalog,
    private val fixStarter: FixStarter,
    private val goalGate: GoalGate,
    private val fixPolicy: FixPolicy,
    private val clock: Clock,
) {
    // now는 방금 GitHub에서 읽은 열린 PR이고, conflicted는 앞에서 읽은 것까지 보아 충돌한 채인지다. 시작했거나 기다리면 true다. 이 PR에 지금 더 할 것이 없다.
    fun start(task: Task, now: PullRequestSnapshot, conflicted: Boolean): Boolean {
        if (task.goalId == null || !conflicted) return false
        // 앞의 일을 하는 중이거나, 고치지 못해 사람을 기다린다.
        if (task.status != TaskStatus.PR_OPENED) return false
        // 합치는 것은 작업을 맡길 때의 기준 branch다. 사람이 바꿨으면 풀리지 않는다.
        if (now.baseBranch != task.baseBranch || projectCatalog.findFor(task) == null) return false
        val fixes: List<TaskFix> = taskFixRepository.findAll(task.id)
        if (fixes.any { it.result != FixResult.DROPPED && it.cause is FixCause.Conflict && it.headCommit == now.headCommit }) return false
        // 풀어도 다른 PR이 병합되면 또 충돌할 수 있다. 사람이 새로 시켰으면 그 뒤부터 다시 센다.
        if (fixes.takeLastWhile { it.cause !is FixCause.ReviewRequest }.count { it.cause is FixCause.Conflict } >= fixPolicy.maxFixes) return false
        // 멈췄거나 상한에 닿은 Goal은 기다려도 풀지 않는다.
        if (goalGate.findStop(task.goalId) != null) return false
        val policy: AutoMergePolicy = autoMergeRepository.findPolicy(checkNotNull(task.projectId))
        val mode: ReviewMode = policy.modeOf(task)
        // 금액만 모자라면 곧 다시 남거나 Goal이 사람에게 묻는다(GoalStepChooser). 그때까지 차례는 다른 PR에 내준다.
        if (goalGate.findHold(task.goalId) != null) {
            if (mode != ReviewMode.OFF) save(task, now, policy, AutoMergeStatus.WAITING, AutoMergeJudge.GOAL_SPENT)
            return true
        }
        // 기준 branch가 막 바뀌어 GitHub가 다시 계산하고 있다. 사람에게 넘기지 않고 다음에 본다.
        if (now.conflicted == null) return true
        // 병합할 PR끼리만 차례를 지킨다.
        val takesTurn: Boolean = mode == ReviewMode.MERGE && !isForPerson(task, fixes)
        if (takesTurn && autoMergeRepository.hasOtherActive(task.projectId, task.id)) {
            save(task, now, policy, AutoMergeStatus.WAITING, AutoMergeState.CONFLICT_WAITING)
            return true
        }
        val started: Boolean = fixStarter.start(task, now.headCommit, FixCause.Conflict)
        if (started && mode != ReviewMode.OFF) save(task, now, policy, if (takesTurn) AutoMergeStatus.ACTIVE else AutoMergeStatus.WAITING, "기준 브랜치와의 충돌을 해결하고 있습니다.")
        return started
    }

    // 충돌을 풀어도 사람이 병합할 PR인지. 사람이 commit을 더했거나, 리뷰의 판정까지 알리며 사람에게 넘긴 것이다.
    // CI가 멈췄거나 GitHub가 병합을 거절해 넘긴 것은 새 commit에서 병합할 수 있어 들지 않는다.
    private fun isForPerson(task: Task, fixes: List<TaskFix>): Boolean {
        if ((pullRequestRepository.find(task.id)?.personCommits ?: 0) > 0) return true
        val held: AutoMergeState = autoMergeRepository.find(task.id)?.takeIf { it.status == AutoMergeStatus.HELD && it.reason != AutoMergeState.CONFLICTED } ?: return false
        val review: TaskFix = fixes.lastOrNull { it.cause is FixCause.MergeReview && it.result != FixResult.DROPPED && it.headCommit == held.headCommit } ?: return false
        return !review.isReviewPassed || findingsReporter.isVerdictTold(review)
    }

    private fun save(task: Task, now: PullRequestSnapshot, policy: AutoMergePolicy, status: AutoMergeStatus, reason: String) {
        val last: AutoMergeState? = autoMergeRepository.find(task.id)
        // 병합을 시켰거나 했는데 앞에서 읽은 PR이 아직 그전의 것일 수 있다. 서버가 병합했다는 기록을 지우지 않는다.
        if (last?.status == AutoMergeStatus.MERGING || last?.status == AutoMergeStatus.MERGED) return
        // 다른 까닭으로 사람에게 넘긴 PR은 기다리는 동안에도 그대로 보여 준다. 앞의 commit을 보고 넘긴 것이면 새로 적는다.
        if (status == AutoMergeStatus.WAITING && last?.status == AutoMergeStatus.HELD && last.headCommit == now.headCommit && last.reason != AutoMergeState.CONFLICTED) return
        // 바뀐 것이 없어도 적는다. 오래 적지 않은 PR은 GitHub에서 읽지 못한 것으로 본다(InboxRepository).
        val at: Instant = Instant.now(clock)
        val headSince: Instant = last?.takeIf { it.headCommit == now.headCommit }?.headSince ?: at
        autoMergeRepository.save(AutoMergeState(task.id, status, now.headCommit, headSince, reason, last?.notified, policy.version, mergeCommit = null, at))
    }
}
