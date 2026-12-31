package com.ade.domain

import com.ade.ConditionalOnAppMode
import com.ade.storage.AutoMergeRepository
import com.ade.storage.PullRequestRepository
import com.ade.storage.TaskRepository
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.concurrent.Callable
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutionException
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.ObjectProvider
import org.springframework.stereotype.Component

// '판정하고 병합'으로 바꾸기 전에, 바꾸면 열린 PR이 어떻게 될지 본다. 판단은 실제로 병합하는 쪽과 같은 AutoMergeJudge가 한다. 읽기만 한다.
// 확인하지 못한 것은 이유와 함께 UNKNOWN으로 둔다. GitHub가 느리거나 닿지 않아도 화면을 막지 않는다.
@Component
@ConditionalOnAppMode
class AutoMergePreviewer(
    private val autoMergeRepository: AutoMergeRepository,
    private val pullRequestRepository: PullRequestRepository,
    private val taskRepository: TaskRepository,
    private val taskFixReader: TaskFixReader,
    private val projectGate: ProjectGate,
    private val agentReader: AgentReader,
    // worker를 끈 서버에는 없다.
    private val autoMergeJudge: ObjectProvider<AutoMergeJudge>,
    private val pullRequests: ObjectProvider<PullRequests>,
    private val mergeApprovalReader: ObjectProvider<MergeApprovalReader>,
    private val clock: Clock,
) {
    private val log: Logger = LoggerFactory.getLogger(javaClass)

    // GitHub에서 읽으려고 한 것. 화면을 열 때마다 읽은 지 오래된 것부터 새로 읽는다. 답을 받지 못했어도 적어, 늦은 PR이 뒤의 것을 막지 않게 한다.
    private val seen: ConcurrentHashMap<TaskId, Seen> = ConcurrentHashMap()

    // 지금은 자동 병합 대상이 아니지만 바꾸면 대상이 될 PR. 오래된 것부터다. Goal의 PR만 병합하고 있으면 모든 PR로 바꿨을 때 따를 것이다. 이미 모든 PR이 따르고 있으면 비어 있다.
    fun preview(project: Project): List<AutoMergeForecast> {
        val policy: AutoMergePolicy = autoMergeRepository.findPolicy(project.id)
        val isMerging: Boolean = policy.mode == ReviewMode.MERGE
        if (isMerging && !policy.goalOnly) return emptyList()
        val found: List<PullRequest> = pullRequestRepository.findOpen(project.id)
        // 밖에서 연 PR은 댓글과 답까지 봐야 해서 미리 보여 주지 않는다.
        val tasks: Map<TaskId, Task> = taskRepository.findAll(found.map { it.taskId }).filter { it.kind != TaskKind.REVIEW }.associateBy { it.id }
        val opened: List<PullRequest> = found.filter { it.taskId in tasks }
        val states: Map<TaskId, AutoMergeState> = autoMergeRepository.findAll(opened.map { it.taskId }).associateBy { it.taskId }
        // 리뷰할 에이전트를 고르지 않았으면 바꿀 때 정해지는 것을 넣는다. 전에 끝낸 리뷰가 있으면 그것을 따른다. 아직 없으면 바꿀 때 만든다.
        val reviewer: String? = policy.reviewer ?: MergeReviewerChooser.REVIEWER.takeIf { agentReader.findForTask(it) != null }
        val applied: AutoMergePolicy = policy.copy(mode = ReviewMode.MERGE, goalOnly = policy.goalOnly && !isMerging, reviewer = reviewer)
        val candidates: List<MergeCandidate> = opened.map { MergeCandidate(tasks.getValue(it.taskId), project.id, it, lastKnown(it, tasks.getValue(it.taskId)), applied, states[it.taskId]) }
            .filter { !policy.goalOnly || (it.task.goalId == null) == isMerging }
        val known: Map<TaskId, Outlook> = candidates.mapNotNull { candidate -> findKnown(candidate)?.let { candidate.task.id to it } }.toMap()
        val read: Map<TaskId, Outlook> = readGitHub(candidates.filter { it.task.id !in known })
        return candidates.map { candidate ->
            val outlook: Outlook = known[candidate.task.id] ?: read.getValue(candidate.task.id)
            AutoMergeForecast(candidate.task, candidate.pullRequest, outlook.kind, outlook.reason)
        }
    }

    private class Outlook(val kind: MergeOutlook, val reason: String)

    // version은 본 때의 PR과 규칙이다. 하나라도 바뀌었으면 다시 읽는다.
    private class Seen(val version: String, val outlook: Outlook, val at: Instant)

    private fun versionOf(candidate: MergeCandidate): String = with(candidate) { "$head ${pullRequest.ciStatus} ${pullRequest.personCommits} ${task.fixNumber} ${policy.version} ${policy.reviewer}" }

    private fun findSeen(candidate: MergeCandidate): Outlook? = seen[candidate.task.id]?.takeIf { it.version == versionOf(candidate) && it.at.isAfter(Instant.now(clock).minus(REMEMBER)) }?.outlook

    private fun remember(candidate: MergeCandidate, outlook: Outlook) {
        val now: Instant = Instant.now(clock)
        // 다른 프로젝트의 것도 오래되면 지운다.
        seen.values.removeIf { it.at.isBefore(now.minus(REMEMBER)) }
        seen[candidate.task.id] = Seen(versionOf(candidate), outlook, now)
    }

    // 서버가 마지막으로 읽어 둔 PR. GitHub에서만 알 수 있는 것(초안, 보호 규칙)은 문제가 없는 것으로 둔다.
    private fun lastKnown(pullRequest: PullRequest, task: Task) = with(pullRequest) {
        PullRequestSnapshot(state, headCommit.orEmpty(), openedAt, endedAt, updatedAt = openedAt, conflicted, baseBranch = task.baseBranch, mergeability = Mergeability.READY)
    }

    // GitHub에 묻지 않아도 아는 것. 더 확인해야 하면 null이다.
    private fun findKnown(candidate: MergeCandidate): Outlook? = when (candidate.task.status) {
        TaskStatus.ASKED -> Outlook(MergeOutlook.UNKNOWN, "ADE가 물은 것에 답을 기다립니다. 답하면 이어서 한 뒤에 봅니다.")
        // 실패했거나 취소했어도 최종 결정권자가 이미 Approve했으면 병합한다. 그것은 GitHub에서만 안다.
        TaskStatus.PR_OPENED, TaskStatus.FAILED, TaskStatus.CANCELED -> findRecorded(candidate)
        else -> Outlook(MergeOutlook.UNKNOWN, if (taskFixReader.findCurrent(candidate.task)?.cause is FixCause.MergeReview) "병합 전 리뷰를 하고 있습니다. 끝난 뒤에 봅니다." else "ADE가 이 PR을 고치고 있습니다. 끝난 뒤에 봅니다.")
    }

    private fun findRecorded(candidate: MergeCandidate): Outlook? {
        val judge: AutoMergeJudge? = autoMergeJudge.ifAvailable
        return when {
            candidate.last?.status == AutoMergeStatus.MERGED -> unknown("ADE가 이미 병합했습니다. GitHub에 반영되기를 기다립니다.")
            judge == null -> unknown("이 서버는 worker를 꺼 두어 GitHub를 읽지 않습니다.")
            // 멈춘 사이에는 PR을 읽지 않아 적어 둔 것이 옛것일 수 있다.
            projectGate.findHold(candidate.repository) != null -> unknown("프로젝트가 일을 맡고 있지 않아 확인하지 않았습니다. 다시 시작한 뒤에 봅니다.")
            candidate.pullRequest.headCommit == null -> unknown("연 지 얼마 되지 않아 아직 읽지 않았습니다.")
            // 기다리면 풀리는 것은 여기서 끝내지 않는다. 초안이거나 기준 branch가 바뀐 PR이면 기다려도 병합하지 않는데, 그것은 GitHub에서만 안다.
            else -> judge.findUnready(candidate)?.let { outlookOf(it) }?.takeIf { it.kind == MergeOutlook.HELD }
        }
    }

    // 정한 시간까지만 읽는다. 그때까지 답이 오지 않은 것은 기다리지 않는다.
    private fun readGitHub(candidates: List<MergeCandidate>): Map<TaskId, Outlook> {
        if (candidates.isEmpty()) return emptyMap()
        val chosen: List<MergeCandidate> = candidates.sortedBy { seen[it.task.id]?.at ?: Instant.EPOCH }.take(MAX_READS)
        val rest: List<MergeCandidate> = candidates - chosen.toSet()
        val executor: ExecutorService = Executors.newFixedThreadPool(READERS, Thread.ofVirtual().name("auto-merge-preview-", 0).factory())
        try {
            val found: List<Future<Outlook>> = executor.invokeAll(chosen.map { Callable { read(it) } }, LIMIT_SECONDS, TimeUnit.SECONDS)
            return chosen.zip(found).associate { (candidate, outlook) -> candidate.task.id to resultOf(outlook, candidate) } +
                rest.associate { it.task.id to (findSeen(it) ?: unknown("열린 PR이 많아 아직 확인하지 않았습니다. 화면을 다시 열면 이어서 확인합니다.")) }
        } finally {
            executor.shutdownNow()
        }
    }

    private fun resultOf(future: Future<Outlook>, candidate: MergeCandidate): Outlook = outcomeOf(future, candidate).also { remember(candidate, it) }

    private fun outcomeOf(future: Future<Outlook>, candidate: MergeCandidate): Outlook = if (future.isCancelled) unknown("GitHub의 답이 늦어 확인하지 못했습니다. 화면을 다시 열면 이어서 확인합니다.") else try {
        future.get()
    } catch (e: ExecutionException) {
        log.warn("켜기 전에 PR을 확인하지 못했다: task={}, pr={}, {}", candidate.task.id.value, candidate.number, e.cause.toString())
        unknown("GitHub에서 읽지 못했습니다. 화면을 다시 열면 다시 읽습니다.")
    }

    // AutoMerger와 같은 차례로 본다. 거기서 합치거나, 리뷰하거나, 병합할 자리에서 멈춘다.
    private fun read(recorded: MergeCandidate): Outlook {
        val judge: AutoMergeJudge = autoMergeJudge.getObject()
        val now: PullRequestSnapshot = pullRequests.getObject().read(recorded.repository, recorded.number)
        // 적어 둔 CI와 사람의 commit은 앞의 것에 대한 것이다. 1분 안에 새로 적는다(PullRequestTracker).
        if (now.state != PullRequestState.OPEN || now.headCommit != recorded.head || now.conflicted == true) return unknown("PR이 방금 바뀌었습니다. 1분쯤 뒤에 다시 봅니다.")
        val candidate: MergeCandidate = with(recorded) { MergeCandidate(task, projectId, pullRequest, now, policy, last, readApproval = mergeApprovalReader.getObject()::read) }
        if (candidate.task.status != TaskStatus.PR_OPENED && !judge.isTakenUp(candidate))
            return Outlook(MergeOutlook.HELD, "작업이 ${if (candidate.task.status == TaskStatus.FAILED) "실패해" else "취소되어"} 직접 확인해야 합니다. 이후 최종 결정권자가 Approve하면 병합을 이어서 진행합니다.")
        judge.findUnready(candidate)?.let { problem ->
            // 켜지 않은 동안에는 이 commit을 언제부터 봤는지 적지 않아, CI가 없는 저장소인지 아직 시작하지 않은 것인지 가릴 수 없다.
            if (problem is MergeObstacle.Wait && candidate.pullRequest.ciStatus == null && candidate.last == null) return unknown("CI 기록이 없습니다. 자동 병합을 켠 뒤 30분 안에 CI가 실행되지 않으면 직접 확인해야 하는 PR로 분류합니다.")
            return outlookOf(problem)
        }
        val fixes: List<TaskFix> = taskFixReader.findAll(candidate.task.id)
        val files: List<ChangedFile> by lazy { judge.findFiles(candidate) }
        val manual: MergeObstacle? by lazy { judge.findManual(candidate, fixes) { files } }
        val review: TaskFix? = judge.findReview(candidate, fixes) { manual }
        judge.findReviewProblem(candidate, review, fixes) { files }?.let { return outlookOf(it) }
        manual?.let { if (it is MergeObstacle.Wait) return outlookOf(it) }
        if (review == null) AutoMergeRules(candidate.policy).findUnreadable(files)?.let { return Outlook(MergeOutlook.HELD, it) }
        manual?.reason?.let { return Outlook(MergeOutlook.HELD, if (review == null) "리뷰한 뒤 승인을 요청합니다. $it" else it) }
        if (review?.result == FixResult.RETURNED && !judge.isFindingAccepted(candidate, review, fixes)) return judge.findFixProblem(candidate)?.let { outlookOf(it) } ?: unknown("이전 리뷰의 지적 사항을 수정한 뒤 다시 리뷰합니다.")
        val doubt: String? = judge.findDoubt(candidate, fixes, files)
        val deepReview: TaskFix? = if (doubt == null) null else judge.findReview(candidate, fixes, isDeep = true) { manual }
        judge.findReviewProblem(candidate, deepReview, fixes) { files }?.let { return outlookOf(it) }
        val isApproved = candidate.approval != null
        val isReviewed: Boolean = if (review == null) judge.isUnreviewedAccepted(candidate, fixes) else doubt == null || deepReview != null
        val base: BaseComparison = judge.compareToBase(candidate)
        // 합치면 commit이 바뀌어 앞의 리뷰는 쓸모없다. 최종 결정권자가 Approve했으면 합친 뒤에 다시 리뷰하지 않는다.
        if (base.behind == 0) judge.findBaseProblem(candidate, base)?.let { return outlookOf(it) }
        if (!isReviewed || (base.behind > 0 && !isApproved)) judge.findReviewerProblem(candidate, fixes)?.let { return outlookOf(it) }
        // 최종 결정권자가 Approve한 PR은 등급이 높아도 병합한다.
        val passing: String = when {
            isApproved -> "통과하면"
            candidate.policy.scope == MergeScope.DOCUMENTS -> "통과하고 등급이 T1이면"
            else -> "통과하고 등급이 T1이나 T2면"
        }
        return Outlook(
            MergeOutlook.CANDIDATE,
            when {
                base.behind > 0 -> "기준 브랜치를 병합하고 CI를 다시 통과하면 ${if (isApproved && isReviewed) "병합" else "리뷰"}합니다."
                isReviewed -> if (isApproved) "최종 결정권자가 Approve했습니다. 바로 병합할 수 있습니다." else "리뷰까지 통과했습니다. 바로 병합할 수 있습니다."
                doubt != null -> "$doubt ${if (review == null) "리뷰와 심층 리뷰를" else "심층 리뷰를"} $passing 병합합니다."
                else -> "규칙에 맞습니다. 리뷰를 $passing 병합합니다."
            },
        )
    }

    private fun outlookOf(obstacle: MergeObstacle): Outlook = when (obstacle) {
        is MergeObstacle.Hold -> Outlook(MergeOutlook.HELD, obstacle.reason)
        is MergeObstacle.Wait -> Outlook(if (obstacle.needsPerson) MergeOutlook.HELD else MergeOutlook.UNKNOWN, obstacle.reason)
    }

    private fun unknown(reason: String) = Outlook(MergeOutlook.UNKNOWN, reason)

    companion object {
        // PR 하나에 GitHub를 열 번쯤 부른다. 한 시간에 부를 수 있는 수는 PR을 따라가고 병합하는 데에도 쓴다.
        private const val MAX_READS = 10
        private const val READERS = 4
        private const val LIMIT_SECONDS = 5L
        private val REMEMBER: Duration = Duration.ofMinutes(5)
    }
}
