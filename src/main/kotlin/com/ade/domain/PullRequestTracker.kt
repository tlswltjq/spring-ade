package com.ade.domain

import com.ade.ConditionalOnWorker
import com.ade.storage.AutoMergeRepository
import com.ade.storage.BaseCiRepository
import com.ade.storage.PullRequestRepository
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Component
import org.springframework.transaction.support.TransactionTemplate

// 열린 PR과 그 CI가 어떻게 됐는지 GitHub에서 읽어 저장하고, CI가 실패했거나, Goal의 PR이 충돌하거나, 사람이 댓글로 시켰으면 고치기를 시작한다. 고칠 것이 없으면 자동 병합의 다음 걸음을 뗀다. 밖에서 연 PR(TaskKind.REVIEW)이면 고치지 않고 판정한다. 서버가 꺼져 있던 사이의 일도 켠 뒤에 읽는다.
@Component
@ConditionalOnWorker
class PullRequestTracker(
    private val gate: GateCoordinator,
    private val pullRequestRepository: PullRequestRepository,
    private val autoMergeRepository: AutoMergeRepository,
    private val baseCiRepository: BaseCiRepository,
    private val pullRequests: PullRequests,
    private val ciRuns: CiRuns,
    private val taskReader: TaskReader,
    private val taskFixReader: TaskFixReader,
    private val ciFixStarter: CiFixStarter,
    private val reviewFixStarter: ReviewFixStarter,
    private val conflictFixStarter: ConflictFixStarter,
    private val autoMerger: AutoMerger,
    private val mergeSender: MergeSender,
    private val outsidePullRequestReviewer: OutsidePullRequestReviewer,
    private val fixFinisher: FixFinisher,
    private val workspaceCleaner: WorkspaceCleaner,
    private val runMetrics: RunMetrics,
    private val transactionTemplate: TransactionTemplate,
    private val clock: Clock,
) {
    private val log: Logger = LoggerFactory.getLogger(javaClass)

    // 이슈의 댓글을 보는 일(IssueRequestSubmitter)도 PR을 읽어 저장한다. 함께 하면 병합된 것을 두 번 세거나 옛 상태로 되돌리므로 PR 하나씩 차례로 한다.
    private val reading = ReentrantLock()

    // 본 지 오래된 것부터 본다. ADE가 연 것이 먼저다. 밖에서 연 PR이 많아도 ADE의 고치기와 병합이 늦어지지 않는다.
    fun track() {
        val own: List<PullRequest> = pullRequestRepository.findToTrack(BATCH)
        own.forEach { trackSafely(it) }
        // 앞의 PR을 병합하면 바로 뒤에 보는 PR이 차례를 얻는다. 기다리던 것부터 보지 않으면, PR이 이어서 들어올 때 먼저 온 것이 계속 밀린다. 한 번에 읽는 것 안에서만 차례를 맞춘다.
        val line: List<TaskId> = autoMergeRepository.findOutsideLine()
        pullRequestRepository.findOutsideToTrack(maxOf(BATCH - own.size, MIN_OUTSIDE)).sortedBy { line.indexOf(it.taskId).takeIf { place -> place >= 0 } ?: line.size }.forEach { trackSafely(it) }
        dropNeedless()
    }

    // 그 작업의 PR이 어떻게 됐는지만 지금 읽어 저장한다. 고치기나 병합은 시작하지 않는다. GitHub에 닿지 않으면 GitHubUnavailableException이다.
    fun refresh(id: TaskId) = reading.withLock { findUnmerged(id)?.let { refresh(it, taskReader.read(id)) } }

    // 그사이 병합된 것을 저장했으면 null이다. 닫힌 것은 다시 열 수 있어 본다.
    private fun findUnmerged(id: TaskId): PullRequest? = pullRequestRepository.find(id)?.takeIf { it.state != PullRequestState.MERGED }

    private fun trackSafely(known: PullRequest) {
        // 읽지 못해도 맨 뒤로 보낸다. 없어진 저장소의 PR이 다른 PR을 막지 않는다.
        transactionTemplate.executeWithoutResult { _ -> pullRequestRepository.markChecked(known.taskId, Instant.now(clock)) }
        try {
            reading.withLock { findUnmerged(known.taskId)?.let { track(it) } }
        } catch (e: Exception) {
            rethrowIfInterrupted(e)
            // 1분마다 되풀이될 수 있어 stack trace는 남기지 않는다.
            log.warn("PR을 읽지 못했다. 나중에 다시 한다: task={}, pr={}, {}", known.taskId.value, known.number, e.toString())
        }
    }

    private fun track(known: PullRequest) {
        val task: Task = taskReader.read(known.taskId)
        val (now: PullRequestSnapshot, conflicted: Boolean) = refresh(known, task)
        if (now.state != PullRequestState.OPEN) return
        val ciStatus: CiStatus? = known.ciStatus.takeIf { now.headCommit == known.headCommit }
        if (task.kind == TaskKind.REVIEW) return trackOutside(task, known, now, ciStatus)
        if (task.status == TaskStatus.QUEUED && dropWithdrawn(task, now)) return
        // 사람이 시킨 것이 먼저다. 고치면 commit이 바뀌어 지금의 CI는 쓸모없다.
        if (reviewFixStarter.start(task, now, ciStatus, conflicted)) return
        if (isBeforePush(task, now)) return
        // 충돌한 PR에는 GitHub Actions가 돌지 않는다. 풀면 commit이 바뀌어 지금의 CI는 쓸모없다.
        if (conflictFixStarter.start(task, now, conflicted)) return
        val status: CiStatus? = trackCi(task, now.headCommit, ciStatus)
        if (gate.advance(task, now)) return
        // CI가 바뀐 것을 처음 본 때에는 앞에서 읽은 PR(now)이 그전의 것이고, 다른 workflow가 막 시작했을 수도 있다. 다음에 볼 때도 그대로면 움직인다.
        // PR을 읽기 전에 하던 일이 있었으면 그사이 끝났어도 다음에 본다. 이미 푼 충돌을 보고 사람에게 넘기게 된다.
        if (task.status in AutoMerger.RESTING && status == ciStatus && now.headCommit == known.headCommit) autoMerger.advance(task.id, now)
    }

    // 고치기를 기다리는 사이에, 그것을 시킨 리뷰를 취소하거나 Approve로 바꿨으면 고치지 않는다. 그만뒀으면 true다.
    private fun dropWithdrawn(task: Task, now: PullRequestSnapshot): Boolean {
        val isWithdrawn: Boolean = taskFixReader.findCurrent(task)?.let { reviewFixStarter.isWithdrawn(task, it, now) } == true
        if (isWithdrawn) drop(task.id)
        return isWithdrawn
    }

    // 밖에서 연 PR은 무엇이 실패했든 고치지 않는다. CI를 읽고 판정만 한다. 바뀐 것을 처음 본 때에는 위와 같은 까닭으로 다음에 한다.
    private fun trackOutside(task: Task, known: PullRequest, now: PullRequestSnapshot, ciStatus: CiStatus?) {
        // 맡지 않기로 했으면 PR이 끝났는지만 본다. 위에서 이미 보았다.
        if (!outsidePullRequestReviewer.isOn(task)) return
        val status: CiStatus? = readCi(task, now.headCommit, ciStatus)
        if (gate.advance(task, now)) return
        if (status == ciStatus && now.headCommit == known.headCommit) outsidePullRequestReviewer.advance(task.id, now)
    }

    // 서버가 commit을 더했는데 GitHub가 아직 그전의 PR을 답했다. 이미 고친 것을 보고 또 고치거나 사람에게 넘기지 않게 다음에 본다.
    // 사람이 그 commit으로 되돌렸을 수도 있어 끝없이 기다리지는 않는다.
    private fun isBeforePush(task: Task, now: PullRequestSnapshot): Boolean = taskFixReader.findAll(task.id).any {
        it.result == FixResult.PUSHED && it.headCommit == now.headCommit && it.finishedAt?.isAfter(Instant.now(clock).minus(PUSH_LIMIT)) == true
    }

    // GitHub에서 읽은 지금의 PR과, 충돌하는지.
    private fun refresh(known: PullRequest, task: Task): Pair<PullRequestSnapshot, Boolean> {
        val now: PullRequestSnapshot = pullRequests.read(task.repository, known.number)
        if (now.state != PullRequestState.OPEN) gate.close(task, now)
        // 기준 branch가 바뀔 때마다 GitHub가 다시 계산한다. 그사이에는 앞에서 읽은 것을 그대로 둔다.
        val conflicted: Boolean = now.conflicted ?: (known.conflicted && now.headCommit == known.headCommit)
        val followed: Task = if (task.kind == TaskKind.REVIEW) outsidePullRequestReviewer.followBase(task, now) else task
        // 저장하면 다시 보지 않으므로 먼저 적는다.
        if (now.state == PullRequestState.MERGED) mergeSender.confirmMerged(task.id, now)
        if (now.state != known.state || now.headCommit != known.headCommit || conflicted != known.conflicted) save(known, now, conflicted, followed)
        return now to conflicted
    }

    private fun save(known: PullRequest, now: PullRequestSnapshot, conflicted: Boolean, task: Task) {
        val repository: RepositoryRef = task.repository
        // 사람이 다른 branch로 돌려 병합했으면 기준 branch에 없는 commit이다. 거기서 찾으면 CI가 없는 것으로 보일 뿐이다.
        val mergeCommit: String? = now.mergeCommit?.takeIf { now.baseBranch == null || now.baseBranch == task.baseBranch }
        val personCommits: Int = when {
            // ADE가 연 PR에 사람이 더한 것을 세는 것이다. 밖에서 연 PR은 모두 남이 쓴 commit이라 세지 않는다.
            task.kind == TaskKind.REVIEW -> 0
            now.headCommit == known.headCommit -> known.personCommits
            else -> pullRequests.countPersonCommits(repository, known.number)
        }
        transactionTemplate.executeWithoutResult {
            pullRequestRepository.update(known.taskId, now, conflicted, personCommits)
            if (task.kind == TaskKind.REVIEW && now.state != PullRequestState.OPEN) outsidePullRequestReviewer.finish(task.id, now.state)
            // 누가 병합했든 그 뒤의 CI를 보기 시작한다. 서버가 병합한 것은 MergeWatcher가 이미 끝까지 보았을 수 있다. 그러면 바꾸지 않는다.
            if (now.state == PullRequestState.MERGED) baseCiRepository.start(known.taskId, mergeCommit, since = now.endedAt ?: Instant.now(clock), now = Instant.now(clock))
            if (now.endedAt != null && now.state != known.state && task.kind != TaskKind.REVIEW) runMetrics.pullRequestEnded(now.state, Duration.between(now.openedAt, now.endedAt), personCommits > 0)
        }
    }

    // 지금의 마지막 commit만 본다. 앞의 commit에서 늦게 끝난 CI에는 움직이지 않는다.
    // 통과한 뒤에도 본다. 같은 commit에서 다른 workflow가 나중에 돌기도 한다.
    private fun trackCi(task: Task, headCommit: String, known: CiStatus?): CiStatus? {
        val status: CiStatus? = readCi(task, headCommit, known)
        if (status == CiStatus.FAILED) ciFixStarter.start(task, headCommit)
        return status
    }

    private fun readCi(task: Task, headCommit: String, known: CiStatus?): CiStatus? {
        val status: CiStatus? = ciRuns.readStatus(task.repository, headCommit)
        if (status != known) transactionTemplate.executeWithoutResult { pullRequestRepository.updateCi(task.id, status) }
        return status
    }

    // 고치기를 기다리는 사이에 PR이 끝났거나, PR을 리뷰하지 않기로 했다. 그대로 두면 자원이 날 때까지 진행 중인 작업으로 남는다. 이미 실행 중이면 그 worker가 끝낸다.
    // 끝난 것을 알아챈 때만이 아니라 늘 찾는다. 그때 실행 중이던 작업이 한도에 걸려 다시 기다릴 수 있다.
    private fun dropNeedless() = pullRequestRepository.findNeedlessInQueue().forEach { drop(it) }

    private fun drop(id: TaskId) = try {
        workspaceCleaner.clean(fixFinisher.finish(taskReader.read(id), FixResult.DROPPED))
    } catch (e: IllegalTaskTransitionException) {
        log.info("그사이 worker가 꺼냈다: task={}", id.value)
    }

    companion object {
        // 한 번에 읽는 수. 1분마다 읽으면 GitHub의 요청 한도(한 시간에 5,000번)를 넘지 않는다. PR마다 두세 번 부르고, 댓글이 바뀌었을 때만 세 번쯤 더 부른다.
        private const val BATCH = 20

        // 밖에서 연 PR은 남는 자리에서 읽는다. 자리가 없어도 이만큼은 읽는다.
        private const val MIN_OUTSIDE = 5

        // push한 commit이 GitHub의 PR에 보이기를 기다리는 시간. 대개 몇 초면 보인다.
        private val PUSH_LIMIT: Duration = Duration.ofMinutes(5)
    }
}
