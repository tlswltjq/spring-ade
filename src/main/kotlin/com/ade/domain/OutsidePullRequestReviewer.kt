package com.ade.domain

import com.ade.ConditionalOnWorker
import com.ade.storage.AutoMergeRepository
import com.ade.storage.PullRequestRepository
import com.ade.storage.ReplyRepository
import com.ade.storage.RestorationRepository
import com.ade.storage.TaskRepository
import java.time.Clock
import java.time.Duration
import java.time.Instant
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Component
import org.springframework.transaction.support.TransactionTemplate

// 밖에서 연 PR(TaskKind.REVIEW)을 판정하고, 판정과 이유를 PR에 댓글로 단다. PullRequestTracker가 그 PR을 볼 때마다 부르고, 한 번에 한 걸음만 한다.
// CI를 통과한 commit마다 한 번 리뷰한다. 같은 commit은 누가 "/ade"로 시켰을 때만 다시 본다. 코드를 고치거나 push하거나 실행하지 않는다. 고치는 것은 PR을 올린 쪽이다.
// 진행은 자동 병합과 같은 곳(AutoMergeState)에 적는다. 병합은 하지 않는다.
@Component
@ConditionalOnWorker
class OutsidePullRequestReviewer(
    private val autoMergeJudge: AutoMergeJudge,
    private val autoMergeRepository: AutoMergeRepository,
    private val pullRequestRepository: PullRequestRepository,
    private val pullRequests: PullRequests,
    private val pullRequestComments: PullRequestComments,
    private val verdictWriter: VerdictWriter,
    private val taskRepository: TaskRepository,
    private val taskReader: TaskReader,
    private val taskFixReader: TaskFixReader,
    private val fixStarter: FixStarter,
    private val requestPolicy: RequestPolicy,
    private val projectCatalog: ProjectCatalog,
    private val restorationRepository: RestorationRepository,
    private val replyRepository: ReplyRepository,
    private val transactionTemplate: TransactionTemplate,
    private val clock: Clock,
) {
    private val log: Logger = LoggerFactory.getLogger(javaClass)

    // 이 작업의 프로젝트가 밖에서 연 PR을 맡고 있는지.
    fun isOn(task: Task): Boolean = task.projectId?.let { autoMergeRepository.findPolicy(it).outside != OutsideReview.OFF } == true

    // 프로젝트의 기준 branch가 바뀌었으면 작업도 그것을 따르게 하고, 앞에서 한 판정은 쓰지 않게 한다. 바꾸는 것이 같은 commit이어도 다르기 때문이다. 다른 작업의 기준 branch는 접수한 뒤 바뀌지 않는다.
    // now는 방금 읽은 PR이다. 옛 기준 branch로 이미 병합했으면 그대로 둔다. 병합한 뒤의 CI는 거기서 돈다.
    fun followBase(task: Task, now: PullRequestSnapshot): Task {
        val repository: TargetRepository = projectCatalog.findReady().find { it.projectId == task.projectId } ?: return task
        if (task.baseBranch == repository.baseBranch || (now.state == PullRequestState.MERGED && now.baseBranch == task.baseBranch)) return task
        transactionTemplate.executeWithoutResult {
            taskRepository.changeBase(task.id, repository)
            autoMergeRepository.forgetNotified(task.id)
        }
        log.info("밖에서 연 PR의 기준 branch가 바뀌었다: task={}, {} -> {}", task.id.value, task.baseBranch, repository.baseBranch)
        return taskReader.read(task.id)
    }

    // now는 방금 GitHub에서 읽은 열린 PR이고, 그 CI까지 저장한 뒤에 부른다.
    fun advance(id: TaskId, now: PullRequestSnapshot) {
        val task: Task = taskReader.read(id)
        val projectId: ProjectId = task.projectId ?: return
        val policy: AutoMergePolicy = autoMergeRepository.findPolicy(projectId)
        // 리뷰하는 중이면 끝난 뒤에 본다.
        if (policy.outside == OutsideReview.OFF || task.status !in RESTING) return
        val candidate = MergeCandidate(task, projectId, checkNotNull(pullRequestRepository.find(id)), now, policy, autoMergeRepository.find(id))
        (findUnready(candidate) ?: judge(candidate))?.let { save(candidate, it) }
    }

    // PR을 보고 정한 것. notice는 PR에 알린 것을 가리는 값이고, 같은 것은 한 번만 댓글로 단다. 알릴 것이 없으면 없다. 이미 알린 것이면 comment가 없다.
    private class Step(val status: AutoMergeStatus, val reason: String, val notice: String? = null, val comment: String? = null)

    // 아직 판정할 때가 아니면 그 까닭. 이미 읽은 것만으로 본다. GitHub의 PR에 그대로 보이는 것이라 댓글은 달지 않는다.
    private fun findUnready(candidate: MergeCandidate): Step? = with(candidate) {
        when {
            now.isDraft -> Step(AutoMergeStatus.RETURNED, "초안(draft) PR입니다. 준비가 끝나면(Ready for review) 봅니다.")
            now.baseBranch != task.baseBranch -> Step(AutoMergeStatus.RETURNED, "프로젝트의 기준 브랜치(`${task.baseBranch}`)로 보낸 PR만 봅니다. 이 PR은 `${now.baseBranch}`로 보냈습니다.")
            pullRequest.conflicted -> Step(AutoMergeStatus.RETURNED, "기준 브랜치와 충돌합니다. PR을 올린 쪽이 풀어 push하면 봅니다.")
            else -> when (pullRequest.ciStatus) {
                CiStatus.PASSED -> null
                CiStatus.RUNNING -> Step(AutoMergeStatus.WAITING, "CI가 끝나기를 기다립니다.")
                CiStatus.FAILED -> Step(AutoMergeStatus.RETURNED, "CI가 실패했습니다. PR을 올린 쪽이 고쳐 CI를 통과하면 봅니다.")
                CiStatus.STOPPED -> Step(AutoMergeStatus.HELD, "CI가 취소됐거나 사람의 승인을 기다립니다. GitHub에서 그 실행을 다시 돌리거나(Re-run) 승인해 통과하면 봅니다.")
                // CI가 없는 저장소의 PR도 코드는 볼 수 있다.
                null -> if (headSince?.isBefore(Instant.now(clock).minus(CI_START_LIMIT)) == true) null else Step(AutoMergeStatus.WAITING, "CI가 시작되기를 기다립니다. 30분이 지나도 시작하지 않으면 CI 없이 봅니다.")
            }
        }
    }

    // 바꿀 것이 없으면 null이다.
    private fun judge(candidate: MergeCandidate): Step? {
        if (isUnchanged(candidate)) return null
        val fixes: List<TaskFix> = taskFixReader.findAll(candidate.task.id)
        // 이 commit을 리뷰하려 한 것. 그만둔 것(DROPPED)은 하지 않은 것이다.
        val seen: List<TaskFix> = fixes.filter { it.cause is FixCause.MergeReview && it.headCommit == candidate.head && it.result != FixResult.DROPPED }
        // 그 가운데 지금의 기준 branch와 견준 것. 다른 branch와 견준 뒤에 되돌아왔으면 그전의 것도 쓰지 않는다. 그사이 기준 branch도 바뀌었고, PR의 마지막 댓글은 다른 판정이다.
        val tried: List<TaskFix> = seen.takeLastWhile { (it.cause as FixCause.MergeReview).isAgainst(candidate.task) }
        val last: TaskFix? = tried.lastOrNull()
        // 처음 보는 commit이면 바로 리뷰한다. 리뷰했거나, 리뷰하지 못한다고 알린 뒤에 시킨 것만 찾는다.
        // 백업에서 되살리기 전에 시킨 것은 이미 했는지 알 수 없어 듣지 않는다.
        val asked: Instant? = (seen.lastOrNull()?.createdAt ?: candidate.headSince?.takeIf { candidate.last?.notified != null })?.let { maxOf(it, restorationRepository.findLast() ?: it) }
        val request: Remark? = asked?.let { findRequest(candidate, since = it) }
        // 운영자가 다시 시켰으면 쓴 금액을 새로 센다. 다른 사람이나 PR을 올린 쪽의 말만으로는 상한을 늘리지 않는다. 올린 쪽은 AI일 수도 있다.
        if (request != null && requestPolicy.accepts(request.author)) transactionTemplate.executeWithoutResult { taskRepository.restartBudget(candidate.task.id) }
        return when {
            last == null || request != null -> start(candidate, fixes)
            // 알린 것이 아니어도 적는다. 그래야 PR이 그대로인 동안 댓글을 다시 읽지 않는다.
            last.result == null -> Step(AutoMergeStatus.HELD, "리뷰를 취소했습니다. 다시 하려면 PR에 `/ade`로 시작하는 댓글을 씁니다.", noticeOf(last))
            !mayRepeat(tried) -> report(candidate, last)
            last.finishedAt?.isBefore(Instant.now(clock).minus(REVIEW_AGAIN_DELAY)) == true -> start(candidate, fixes)
            else -> Step(AutoMergeStatus.WAITING, "리뷰를 끝내지 못했습니다. 잠시 뒤 한 번 더 합니다.")
        }
    }

    // 알린 뒤에는 무언가 바뀌었을 때만 댓글을 다시 읽는다. PR의 updated_at이 바뀌지 않는 것도 있어 가끔은 그냥 본다.
    private fun isUnchanged(candidate: MergeCandidate): Boolean = with(candidate) {
        last?.notified != null && last.headCommit == head && last.policyVersion == policy.version && !now.updatedAt.isAfter(last.updatedAt) && last.updatedAt.isAfter(Instant.now(clock).minus(LOOK_ANYWAY))
    }

    // since 뒤에 "/ade"로 시킨 것. 지적이 틀렸다고 알리거나 다시 봐 달라고 할 때 쓴다. 코드를 고치지 않는 일이라 저장소에 권한이 있으면 누구의 것이든 듣는다. PR을 올린 쪽은 저장소에 쓸 수 있는 bot일 수도 있어 이름으로 가린다.
    private fun findRequest(candidate: MergeCandidate, since: Instant): Remark? = with(candidate) {
        pullRequestComments.findAll(repository, number).filter { it.isRequest && !it.isFromServer && it.writtenAt.isAfter(since) }
            .let { requests -> requests.lastOrNull { requestPolicy.accepts(it.author) } ?: requests.lastOrNull { it.author.trusted || it.author.login == now.author } }
    }

    // agent가 답하지 않은 것처럼 commit의 잘못이 아닐 수 있는 것만 한 번 더 한다.
    private fun mayRepeat(tried: List<TaskFix>): Boolean = tried.count { it.isReviewUnfinished } == 1 && tried.last().isReviewRepeatable

    private fun start(candidate: MergeCandidate, fixes: List<TaskFix>): Step = with(candidate) {
        val files: List<ChangedFile> = pullRequests.findFiles(repository, number)
        if (files.isEmpty()) return Step(AutoMergeStatus.RETURNED, "바뀐 파일이 없습니다.", "$head empty")
        if (AutoMergeRules.isTooLong(files)) return holdUnread(this, "${AutoMergeRules.TOO_LONG} 나누어 올리면 봅니다.")
        // 에이전트가 없거나 쓸 금액이 남지 않았다.
        autoMergeJudge.findReviewerProblem(this, fixes)?.let { return holdUnread(this, "${it.reason} ADE를 운영하는 사람이 PR에 `/ade`로 시작하는 댓글을 쓰면 다시 합니다.") }
        val reviewer: String = checkNotNull(policy.reviewer)
        if (!fixStarter.start(task, head, FixCause.MergeReview(reviewer, task.baseBranch))) return Step(AutoMergeStatus.WAITING, "곧 리뷰를 시작합니다.")
        Step(AutoMergeStatus.WAITING, "$reviewer 에이전트가 리뷰합니다.")
    }

    // 리뷰를 시작하지 못했다.
    private fun holdUnread(candidate: MergeCandidate, reason: String) = Step(AutoMergeStatus.HELD, reason, "${candidate.head} $reason".take(MAX_NOTICE_LENGTH), verdictWriter.unread(reason))

    private fun report(candidate: MergeCandidate, review: TaskFix): Step = with(candidate) {
        val notice: String = noticeOf(review)
        // 이미 알렸으면 댓글을 다시 쓰지 않는다.
        val isNew: Boolean = last?.notified != notice
        when {
            review.result == FixResult.APPROVED -> Step(AutoMergeStatus.HELD, "병합해도 된다고 판정했습니다. 병합은 사람이 합니다.", notice, if (isNew) verdictWriter.approved(this, review, findRuleProblem(this)) else null)
            review.result == FixResult.RETURNED -> Step(AutoMergeStatus.RETURNED, "고칠 것이 있다고 판정했습니다. PR을 올린 쪽이 고쳐 push하면 다시 봅니다.", notice, if (isNew) verdictWriter.returned(this, review) else null)
            review.isReviewUnfinished -> Step(AutoMergeStatus.HELD, "리뷰를 끝내지 못했습니다.", notice, if (isNew) verdictWriter.unfinished(review) else null)
            else -> Step(AutoMergeStatus.HELD, "사람이 정해야 한다고 판정했습니다.", notice, if (isNew) verdictWriter.held(this, review) else null)
        }
    }

    // 번호만으로는 모자란다. 백업에서 되살리면 번호가 되감겨, 다른 리뷰의 판정을 이미 단 것으로 본다.
    private fun noticeOf(review: TaskFix): String = "review ${review.number} ${review.createdAt}"

    // 자동 병합의 규칙으로는 사람이 볼 PR이면 그 까닭. 병합하는 사람이 알게 한다.
    private fun findRuleProblem(candidate: MergeCandidate): String? = AutoMergeRules(candidate.policy).findProblem(pullRequests.findFiles(candidate.repository, candidate.number))

    private fun save(candidate: MergeCandidate, step: Step) = with(candidate) {
        val now: Instant = Instant.now(clock)
        if (last?.status != step.status || last.reason != step.reason) log.info("밖에서 연 PR: task={}, pr={}, {}, {}", task.id.value, number, step.status, step.reason)
        transactionTemplate.executeWithoutResult {
            autoMergeRepository.save(AutoMergeState(task.id, step.status, head, headSince ?: now, step.reason.take(MAX_REASON_LENGTH), step.notice, policy.version, mergeCommit = null, now))
            // CI를 다시 돌리면 알린 것(notice)이 지워졌다가 같은 것으로 돌아온다. 그때 또 달지 않는다.
            if (step.comment != null) replyRepository.appendIfAbsent(Reply.once("verdict:${task.id.value}:${step.notice}", repository, number, step.comment, now))
        }
    }

    companion object {
        // 리뷰를 시작할 수 있는 상태. 취소한 뒤에도 새 commit이나 "/ade"는 본다.
        private val RESTING: Set<TaskStatus> = setOf(TaskStatus.PR_OPENED, TaskStatus.CANCELED, TaskStatus.FAILED)
        private val LOOK_ANYWAY: Duration = Duration.ofMinutes(10)
        private val REVIEW_AGAIN_DELAY: Duration = Duration.ofMinutes(5)
        private val CI_START_LIMIT: Duration = Duration.ofMinutes(30)
        private const val MAX_REASON_LENGTH = 500
        private const val MAX_NOTICE_LENGTH = 600
    }
}
