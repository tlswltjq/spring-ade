package com.ade.domain

import com.ade.ConditionalOnAppMode
import com.ade.storage.AutoMergeRepository
import com.ade.storage.GoalRepository
import com.ade.storage.PullRequestRepository
import com.ade.storage.TaskRepository
import java.time.Clock
import java.time.Duration
import java.time.Instant
import org.springframework.stereotype.Component

// 나눈 이슈가 어디까지 왔는지 읽는다. 작업의 상태보다 PR을 먼저 본다. 고치기에 실패한 작업의 PR도 병합할 수 있다.
@Component
@ConditionalOnAppMode
class GoalProgressReader(
    private val goalRepository: GoalRepository,
    private val taskRepository: TaskRepository,
    private val pullRequestRepository: PullRequestRepository,
    private val autoMergeRepository: AutoMergeRepository,
    private val taskFixReader: TaskFixReader,
    private val goalQuestions: GoalQuestions,
    private val priorTaskReader: PriorTaskReader,
    private val clock: Clock,
) {
    // number의 차례다. 지난 바퀴의 것도 든다.
    fun read(goal: Goal): List<GoalIssueProgress> {
        // 작업은 프로젝트의 id로 찾는다. 이름은 쓰지 않는다(RepositoryRef.key).
        val repository = RepositoryRef(goal.projectId.value, goal.projectId)
        val works: List<Work> = goalRepository.findIssues(goal.id).map { read(repository, it) }
        // 앞의 PR이 병합되거나 사람이 답하기를 기다린 시간은 움직이지 않은 시간이 아니다.
        val movedAt: Instant? = (works.mapNotNull { it.pullRequest?.endedAt } + goalQuestions.findAll(goal.id).mapNotNull { it.answeredAt }).maxOrNull()
        val found: MutableMap<Int, GoalIssueProgress?> = mutableMapOf()
        fun progressOf(work: Work): GoalIssueProgress? {
            if (work.issue.number in found) return found[work.issue.number]
            // 서로를 기다리는 모양이면 여기서 그친다.
            found[work.issue.number] = null
            val priors: List<GoalIssueProgress> = findPriors(work, works).mapNotNull { progressOf(it) }
            val halt: String? = findHalt(work, works, movedAt) { progressOf(it)?.state }
            return assess(work, priors, halt, movedAt).also { found[work.issue.number] = it }
        }
        return works.mapNotNull { progressOf(it) }
    }

    // 먼저 끝나야 할 이슈들. 사람이 순서를 바꿔 맡겼으면 나눈 순서가 아니라 작업이 정말 기다리는 것이다.
    private fun findPriors(work: Work, works: List<Work>): List<Work> {
        if (work.task == null) return works.filter { it.issue.number in work.issue.after }
        if (!work.isWaiting) return emptyList()
        // 그 이슈를 사람이 다시 맡겼으면 기다리는 작업이 이슈의 마지막 작업과 다르다. 기다리는 것이 멈췄으면 그래도 이슈로 찾아, 다음 바퀴가 다시 정하게 한다.
        val waited: List<PriorTask> = priorTaskReader.read(work.task.after).filterNot { it.isDone }
        return works.filter { prior -> waited.any { it.task.issueNumber == prior.issue.issue.number && (it.isStopped || prior.decides(it.task)) } }
    }

    // 작업이 저절로 시작하지 못할 까닭. 이어진 것의 맨 앞을 본다. 이슈의 순서만 보면 사람이 다시 맡긴 이슈의 옛 작업이나, 사람이 Goal 밖의 작업을 기다리게 한 것이 빠져 작업 하나가 언제까지나 기다린다.
    private fun findHalt(work: Work, works: List<Work>, movedAt: Instant?, stateOf: (Work) -> GoalIssueState?): String? {
        val task: Task = work.task?.takeIf { work.isWaiting && it.after.isNotEmpty() } ?: return null
        return priorTaskReader.findBlockers(listOf(task))[task.id].orEmpty().firstNotNullOfOrNull { front ->
            // 이슈의 마지막 작업이면 Goal이 하는 일이라 이슈의 상태를 따른다. 다시 시킬 것이면 실패했어도 멈춘 것이 아니다.
            val state: GoalIssueState? = works.find { it.decides(front.task) }?.let { stateOf(it) }
            when {
                state == null || state == GoalIssueState.DONE || state in SETTLED_UNDONE -> findHalt(front, movedAt)
                // 바로 앞의 이슈면 그것을 기다린다고만 적는다(assess). 사이에 Goal 밖의 작업이 있으면 무엇 때문인지 여기서 적는다.
                state == GoalIssueState.PERSON && front.task.id !in task.after -> "선행 이슈 #${front.task.issueNumber}에 직접 확인할 사항이 있습니다."
                else -> null
            }
        }
    }

    private fun findHalt(front: PriorTask, movedAt: Instant?): String? {
        val pullRequest: PullRequest? = pullRequestRepository.find(front.task.id)
        return when {
            front.isStopped -> "선행 이슈 #${front.task.issueNumber}의 작업이 중단되어 시작하지 못합니다."
            pullRequest == null || !front.task.status.isEnded -> null
            else -> findProblem(front.task, pullRequest, autoMergeRepository.find(front.task.id), movedAt)?.let { "선행 작업의 PR #${pullRequest.number}: $it" }
        }
    }

    private data class Work(val issue: GoalIssue, val task: Task?, val pullRequest: PullRequest?, val merge: AutoMergeState?) {
        // 맡겼지만 아직 시작하지 않았다. 먼저 끝나야 할 것은 이때만 상관있다.
        val isWaiting: Boolean get() = task?.status == TaskStatus.QUEUED && pullRequest == null

        // 멈추지 않은 작업이 끝날지를 이 이슈의 상태로 말할 수 있다. 다른 작업을 다시 맡겼거나 앞의 바퀴나 바꾼 지시에서 뺀 이슈면, 이슈는 하지 못한 것이어도 그 작업의 PR은 병합할 수 있다.
        fun decides(prior: Task): Boolean = task?.id == prior.id && issue.status != GoalIssueStatus.DROPPED && issue.status != GoalIssueStatus.WITHDRAWN
    }

    private fun read(repository: RepositoryRef, issue: GoalIssue): Work {
        // 사람이 이슈에 "/ade"로 다시 맡겼을 수 있어 마지막 것을 본다.
        val task: Task? = issue.issue.number?.let { taskRepository.findAll(repository, it).lastOrNull { task -> task.kind == TaskKind.CHANGE } }
        return Work(issue, task, task?.let { pullRequestRepository.find(it.id) }, task?.let { autoMergeRepository.find(it.id) })
    }

    private fun assess(work: Work, priors: List<GoalIssueProgress>, halt: String?, movedAt: Instant?): GoalIssueProgress {
        // 하나라도 끝나지 못하면 시작하지 못한다.
        val blocked: Boolean = priors.any { it.state in SETTLED_UNDONE }
        val (issue: GoalIssue, task: Task?, pullRequest: PullRequest?) = work
        val needsMoney: Boolean = issue.status == GoalIssueStatus.OPEN && needsMoney(work)
        fun progress(state: GoalIssueState, reason: String? = null) = GoalIssueProgress(issue, task, pullRequest, state, reason, needsMoney)
        return when {
            issue.status == GoalIssueStatus.DONE -> progress(GoalIssueState.DONE)
            issue.status == GoalIssueStatus.DROPPED -> progress(GoalIssueState.FAILED, issue.reason)
            pullRequest?.state == PullRequestState.MERGED -> progress(GoalIssueState.DONE)
            // 그만두기 전에 이미 병합했으면 위에서 끝난 것이다.
            issue.status == GoalIssueStatus.WITHDRAWN -> progress(GoalIssueState.WITHDRAWN, issue.reason)
            pullRequest?.state == PullRequestState.CLOSED -> progress(GoalIssueState.STOPPED, "PR을 병합하지 않고 닫았습니다(#${pullRequest.number}).")
            task == null -> if (blocked) progress(GoalIssueState.BLOCKED, BLOCKED) else progress(GoalIssueState.TODO)
            !task.status.isEnded -> when {
                pullRequest != null || task.status != TaskStatus.QUEUED -> progress(GoalIssueState.RUNNING)
                blocked -> progress(GoalIssueState.BLOCKED, BLOCKED)
                halt != null -> progress(GoalIssueState.PERSON, halt)
                priors.any { it.state == GoalIssueState.PERSON } -> progress(GoalIssueState.PERSON)
                else -> progress(GoalIssueState.RUNNING)
            }
            // 확인하지 못한 것을 끝난 것으로 보고 뒤의 이슈를 시작하지 않는다. 까닭을 보고 다음 바퀴가 다시 정한다. 그전에 사람이 끝난 것으로 하면 끝난 것이다.
            task.isUndecided -> progress(GoalIssueState.FAILED, describe(checkNotNull(task.noChange)))
            task.status == TaskStatus.NO_CHANGES -> progress(GoalIssueState.DONE)
            task.status == TaskStatus.FAILED && isRetryable(task.failureCause) && issue.retries < MAX_RETRIES -> progress(GoalIssueState.RETRY)
            pullRequest != null -> findProblem(task, pullRequest, work.merge, movedAt)?.let { progress(GoalIssueState.PERSON, "PR #${pullRequest.number}: $it") } ?: progress(GoalIssueState.RUNNING)
            task.status == TaskStatus.FAILED -> progress(GoalIssueState.FAILED, task.failureReason)
            task.status == TaskStatus.CANCELED -> progress(GoalIssueState.STOPPED, "작업을 취소했습니다.")
            // PR을 방금 열었다.
            else -> progress(GoalIssueState.RUNNING)
        }
    }

    private fun describe(noChange: NoChange): String =
        listOfNotNull("코드 변경 없이 끝났습니다. ${NoChange.describe(noChange.result)} ${noChange.note}", noChange.reason?.let { "에이전트가 설명한 이유: $it" }).joinToString("\n")

    // 열린 PR이 저절로 병합되지 않을 까닭. 서버가 더 할 것이 있으면 null이다.
    private fun findProblem(task: Task, pullRequest: PullRequest, state: AutoMergeState?, movedAt: Instant?): String? {
        if (task.status == TaskStatus.FAILED) return "고치지 못했습니다. ${task.failureReason.orEmpty()}".trim()
        if (task.status == TaskStatus.CANCELED) return "고치기를 취소했습니다."
        val policy: AutoMergePolicy = autoMergeRepository.findPolicy(checkNotNull(task.projectId))
        if (!policy.enabled) return policy.haltedReason ?: "자동 병합이 꺼져 있어 직접 병합해야 합니다."
        // 자동 병합이 보지 않는다(AutoMerger).
        if (policy.goalOnly && task.goalId == null) return "자동 병합이 목표의 PR만 병합하므로 직접 병합해야 합니다."
        val fixes: List<TaskFix> = taskFixReader.findAll(task.id)
        val pushedAt: Instant? = fixes.filter { it.result == FixResult.PUSHED }.mapNotNull { it.finishedAt }.maxOrNull()
        // 방금 끝난 리뷰도 움직인 것이다. 끝내지 못했으면 한 번 더 한다.
        val since: Instant = (fixes.mapNotNull { it.finishedAt } + listOfNotNull(state?.headSince ?: task.updatedAt, movedAt)).max()
        fun isPast(limit: Duration): Boolean = since.isBefore(Instant.now(clock).minus(limit))
        return when {
            // 넘긴 뒤에 고쳤거나 리뷰했으면 그전에 적은 것이다. 자동 병합이 다시 보고 새로 적는다(AutoMerger).
            state?.status == AutoMergeStatus.HELD && pushedAt?.isAfter(state.updatedAt) != true && !task.updatedAt.isAfter(state.updatedAt) -> state.reason ?: "직접 확인해야 합니다."
            // 자동 병합은 고칠 것이 아니라고 본 뒤에야 이렇게 적는다(PullRequestTracker). CI가 오래 돌다 막 실패했으면 아직 적지 않았다.
            pullRequest.ciStatus == CiStatus.FAILED && isPast(CI_FIX_LIMIT) && (state == null || state.reason == AutoMergeJudge.CI_FAILED) -> "CI가 실패했으며, 더 이상 자동으로 수정하지 않습니다."
            isPast(STALE) -> "오래 움직이지 않았습니다. ${state?.reason.orEmpty()}".trim()
            else -> null
        }
    }

    // 열린 PR에 서버가 할 것이 남았는데, Goal에 금액이 남지 않았으면 하지 못하는 것. 리뷰, CI 고치기, 충돌 풀기다.
    private fun needsMoney(work: Work): Boolean = work.task?.status == TaskStatus.PR_OPENED && work.pullRequest?.state == PullRequestState.OPEN &&
        (work.pullRequest.conflicted || work.merge?.reason in SHORT_OF_MONEY)

    companion object {
        private val SHORT_OF_MONEY: Set<String?> = setOf(AutoMergeJudge.GOAL_SPENT, AutoMergeJudge.GOAL_LIMITED, AutoMergeJudge.CI_FAILED)

        // 이 뒤의 이슈는 시작하지 못한다.
        private val SETTLED_UNDONE: Set<GoalIssueState> = setOf(GoalIssueState.FAILED, GoalIssueState.STOPPED, GoalIssueState.BLOCKED, GoalIssueState.WITHDRAWN)
        private const val BLOCKED = "선행 이슈가 완료되지 않아 시작하지 않았습니다."
        const val MAX_RETRIES = 1
        private val CI_FIX_LIMIT: Duration = Duration.ofMinutes(10)

        // 예: 기준 branch의 CI가 계속 실패해 있다.
        private val STALE: Duration = Duration.ofHours(3)

        // 맡은 일이 아니라 서버나 GitHub 때문에 실패한 것. 다시 하면 될 수 있다.
        private val OUTSIDE: Set<FailureCause> = setOf(
            FailureCause.PREPARATION, FailureCause.PROJECT_BLOCKED, FailureCause.INTERRUPTED, FailureCause.RESOURCE_SETTING, FailureCause.CHECK_NOT_RUN,
            FailureCause.PUSH_FAILED, FailureCause.RESULT_NOT_SAVED, FailureCause.RESTORED,
        )

        fun isRetryable(cause: FailureCause?): Boolean = cause in OUTSIDE
    }
}

// 나눈 이슈 하나의 지금.
class GoalIssueProgress(
    val issue: GoalIssue,
    // 그 이슈의 마지막 작업. 아직 맡기지 않았으면 없다.
    val task: Task?,
    val pullRequest: PullRequest?,
    val state: GoalIssueState,
    // 사람이 봐야 하거나 하지 못한 까닭.
    val reason: String?,
    // PR을 병합하기까지 agent를 더 실행해야 한다.
    val needsMoney: Boolean = false,
) {
    val isMerged: Boolean get() = pullRequest?.state == PullRequestState.MERGED

    // 사람이 읽을 이름. 예: "#12 로그인 고치기"
    val label: String get() = "${issue.issue.number?.let { "#$it " }.orEmpty()}${issue.title}"
}

enum class GoalIssueState {
    // 아직 맡기지 않았다.
    TODO,

    // 서버가 하고 있다. PR의 CI나 리뷰를 기다리는 것도 든다.
    RUNNING,

    // 병합했거나 바꿀 것이 없었다.
    DONE,

    // 작업의 문제가 아닌 까닭으로 실패해 다시 시킬 것이다.
    RETRY,

    // PR이 열려 있고 사람이 봐야 한다.
    PERSON,

    // 사람이 취소했거나 PR을 닫았다. 다시 만들지 않고 묻는다.
    STOPPED,

    // 실패했다. 다음 바퀴가 다시 정한다.
    FAILED,

    // 앞의 이슈가 끝나지 않아 시작하지 못한다.
    BLOCKED,

    // 지시가 바뀌어 하지 않기로 했다.
    WITHDRAWN,
    ;

    // 아직 할 것이 있어, 지시가 바뀌어도 다음 바퀴로 이어 갈 수 있다.
    val isLive: Boolean get() = this == TODO || this == RUNNING || this == RETRY || this == PERSON
}
