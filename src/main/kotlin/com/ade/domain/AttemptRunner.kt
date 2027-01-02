package com.ade.domain

import com.ade.ConditionalOnWorker
import com.ade.storage.TaskAttemptRepository
import com.ade.storage.isDatabaseOutage
import java.time.Clock
import java.time.Duration
import java.time.Instant
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.ObjectProvider
import org.springframework.stereotype.Component
import org.springframework.transaction.support.TransactionTemplate

// 시도 하나를 준비하고 실행해 결과를 저장한다. 성공하지 못했으면 작업도 FAILED나 CANCELED로 끝내고, 사용 한도에 걸렸으면 다시 기다리게 한다.
// 연 PR을 고칠 필요가 없어졌거나 맡은 일의 PR이 이미 있으면 agent를 실행하지 않고 PR_OPENED로 간다.
@Component
@ConditionalOnWorker
class AttemptRunner(
    private val taskPreparer: TaskPreparer,
    private val agentRunner: AgentRunner,
    private val taskAttemptRepository: TaskAttemptRepository,
    private val taskMover: TaskMover,
    private val fixFinisher: FixFinisher,
    private val taskFixReader: TaskFixReader,
    private val taskReader: TaskReader,
    private val workspaceManager: WorkspaceManager,
    private val pullRequestLinker: PullRequestLinker,
    private val workspaceCleaner: WorkspaceCleaner,
    private val runMetrics: RunMetrics,
    private val activityRecorder: ActivityRecorder,
    private val outageWaiter: OutageWaiter,
    private val unfinishedKeeper: UnfinishedKeeper,
    // ade.mode=app에만 있다.
    private val findingRecorder: ObjectProvider<FindingRecorder>,
    private val transactionTemplate: TransactionTemplate,
    private val clock: Clock,
) {
    private val log: Logger = LoggerFactory.getLogger(javaClass)

    // 실행은 오래 걸린다. 트랜잭션은 끝난 뒤 저장할 때만 연다.
    fun run(claimed: ClaimedTask, assignment: AgentAssignment): AgentResult {
        var dropped = false
        var earlier: EarlierPush? = null
        var prUrl: String? = null
        val result: AgentResult = try {
            runAgent(claimed, assignment)
        } catch (e: FixDroppedException) {
            dropped = true
            earlier = findEarlierPush(claimed)
            AgentResult(AgentOutcome.CANCELED, failureReason = e.reason, agentStarted = false)
        } catch (e: PullRequestExistsException) {
            prUrl = e.prUrl
            AgentResult(AgentOutcome.CANCELED, failureReason = e.message, agentStarted = false)
        } catch (e: AgentInterruptedException) {
            saveInterrupted(claimed, assignment, e.result)
            throw e
        }
        // DB를 기다린 시간은 실행한 시간이 아니다. 한도에 걸린 때를 늦게 적으면 이미 초기화된 자원을 한 시간 더 쉬게 한다(LastLimit).
        val finishedAt: Instant = Instant.now(clock)
        // 실패를 저장하고 작업 공간을 지우기 전에 모은다.
        val unfinished: CollectedChanges? = if (result.outcome == AgentOutcome.TIMED_OUT && !claimed.cancel.isReceived) unfinishedKeeper.collect(claimed.task) else null
        // agent의 결과는 아직 memory에만 있다. DB에 닿을 때까지 기다린다.
        outageWaiter.save(isSaved = { taskAttemptRepository.isEnded(claimed.attempt.id) }) {
            finish(claimed, assignment, result, finishedAt)
            val took: Duration = Duration.between(claimed.attempt.startedAt, finishedAt)
            runMetrics.finished(FinishedRun(RunKind.TASK, assignment.reservation.resource, result.outcome, took, result.usage))
            // 작업의 결과를 이슈에 알릴 때 보관 결과도 적으므로 작업을 옮기기 전에 저장한다.
            if (unfinished != null && !claimed.cancel.isReceived) unfinishedKeeper.save(claimed.task, claimed.attempt.id, unfinished, finishedAt)
            // 어느 쪽이든 취소를 받았으면 CANCELED가 된다.
            when {
                dropped -> {
                    earlier?.let { taskAttemptRepository.savePushed(it.maker, it.commit) }
                    fixFinisher.finish(claimed.task, if (earlier == null) FixResult.DROPPED else FixResult.PUSHED)
                }
                prUrl != null -> pullRequestLinker.link(claimed.task, prUrl)
                result.outcome == AgentOutcome.SUCCEEDED -> {}
                // 작업의 문제가 아니다. 그 자원은 초기화될 때까지 쓰지 않으므로(ResourceState), 이어 맡을 에이전트가 있으면 넘어가고 없으면 초기화를 기다린다.
                result.outcome == AgentOutcome.LIMIT_EXCEEDED -> taskMover.move(claimed.task, TaskStatus.QUEUED)
                else -> taskMover.move(claimed.task, TaskStatus.FAILED, TaskFailure(causeOf(result), reasonOf(result, assignment)))
            }
        }
        if (result.outcome != AgentOutcome.SUCCEEDED) {
            workspaceCleaner.clean(claimed.task)
        }
        return result
    }

    // 응답에 맡은 일과 관계없는 문제가 있으면 등록할 이슈로 함께 적고, 응답에서는 뺀다.
    private fun finish(claimed: ClaimedTask, assignment: AgentAssignment, result: AgentResult, finishedAt: Instant) {
        val response: String? = if (result.outcome == AgentOutcome.SUCCEEDED) findingRecorder.ifAvailable?.record(claimed, result.finalResponse, finishedAt) ?: result.finalResponse else result.finalResponse
        taskAttemptRepository.finish(claimed.attempt.id, result.withResponse(response), assignment.reservation.charge(result), finishedAt)
    }

    // 시도만 끝낸다. 작업은 RUNNING으로 두어 다시 켤 때 이어 간다(InterruptedTaskRecoverer). 서버가 멈추는 중이라 저장은 한 번만 해 본다. 하지 못하면 쓴 양을 모르는 시도로 남는다.
    private fun saveInterrupted(claimed: ClaimedTask, assignment: AgentAssignment, result: AgentResult) {
        try {
            transactionTemplate.executeWithoutResult {
                finish(claimed, assignment, result, Instant.now(clock))
            }
        } catch (e: Exception) {
            log.warn("끊긴 실행이 쓴 양을 저장하지 못했다: attempt={}, {}", claimed.attempt.id.value, e.toString())
        }
    }

    // 앞의 시도가 push하고 저장하기 전에 서버가 멈췄고, 다시 켠 뒤의 검증에서 떨어졌다. PR의 commit이 달라져 더 고칠 수 없지만, 그것은 그 시도가 고친 것이다.
    private fun findEarlierPush(claimed: ClaimedTask): EarlierPush? {
        val fix: TaskFix = taskFixReader.findCurrent(claimed.task)?.takeIf { it.cause !is FixCause.MergeReview } ?: return null
        val maker: AttemptRecord = taskReader.readHistory(claimed.task.id).attempts.lastOrNull { it.fixNumber == fix.number && it.status == AttemptStatus.SUCCEEDED } ?: return null
        return try {
            workspaceManager.findPushed(claimed.task, fix)?.let { EarlierPush(maker.id, it) }
        } catch (e: Exception) {
            rethrowIfInterrupted(e)
            log.warn("앞의 시도가 push했는지 확인하지 못해, 하지 않은 것으로 적는다: task={}", claimed.task.id.value, e)
            null
        }
    }

    // 앞의 시도가 PR에 더한 commit.
    private class EarlierPush(val maker: AttemptId, val commit: String)

    private fun runAgent(claimed: ClaimedTask, assignment: AgentAssignment): AgentResult {
        var agentStarted = false
        return try {
            val job: AgentJob = outageWaiter.run(isCanceled = { claimed.cancel.isReceived }) { taskPreparer.prepare(claimed, assignment) }
            if (claimed.cancel.isReceived) {
                CANCELED_BEFORE_START
            } else {
                agentStarted = true
                activityRecorder.open(claimed.attempt.id).use { agentRunner.runWithReviewParts(job.reporting(it::add)) }
            }
        } catch (e: FixDroppedException) {
            throw e
        } catch (e: PullRequestExistsException) {
            throw e
        } catch (e: Exception) {
            // RUNNING으로 두면 다음에 시작할 때 다시 기다리게 한다(InterruptedTaskRecoverer).
            try {
                rethrowIfInterrupted(e)
            } catch (interrupted: InterruptedException) {
                throw if (agentStarted) interrupted else AgentInterruptedException(INTERRUPTED_BEFORE_START)
            }
            // GitHub나 DB를 기다리다 취소를 받았다.
            if ((e is GitHubUnavailableException || isDatabaseOutage(e)) && claimed.cancel.isReceived) return CANCELED_BEFORE_START
            // 예외 메시지에는 경로 같은 값이 섞일 수 있어 로그에만 남긴다.
            log.error("에이전트를 실행하지 못했다: task={}", claimed.task.id.value, e)
            val reason: String = (e as? TaskPreparationException)?.reason ?: "에이전트를 실행하지 못했습니다."
            AgentResult(AgentOutcome.FAILED, failureReason = reason, agentStarted = agentStarted && e !is AgentNotStartedException)
        }
    }

    private fun causeOf(result: AgentResult): FailureCause = when {
        result.outcome == AgentOutcome.TIMED_OUT -> FailureCause.TIME_LIMIT
        result.outcome == AgentOutcome.BUDGET_EXCEEDED -> FailureCause.BUDGET
        !result.agentStarted -> FailureCause.PREPARATION
        else -> FailureCause.AGENT
    }

    private fun reasonOf(result: AgentResult, assignment: AgentAssignment): String =
        listOfNotNull(result.failureReason ?: NO_REASON, assignment.budgetNote.takeIf { result.outcome == AgentOutcome.BUDGET_EXCEEDED }).joinToString(" ")

    companion object {
        private val CANCELED_BEFORE_START = AgentResult(AgentOutcome.CANCELED, failureReason = "에이전트를 실행하기 전에 취소했습니다.", agentStarted = false)
        private val INTERRUPTED_BEFORE_START = AgentResult(AgentOutcome.INTERRUPTED, failureReason = AgentResult.SERVER_STOPPED, agentStarted = false)
        private const val NO_REASON = "에이전트가 이유를 남기지 않고 실패했습니다."
    }
}
