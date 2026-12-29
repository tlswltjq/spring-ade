package com.ade.domain

import com.ade.ConditionalOnAppMode
import com.ade.ConditionalOnWorker
import com.ade.storage.IssueFlowRepository
import com.ade.storage.IssueTriageRepository
import com.ade.storage.ProjectRepository
import com.ade.storage.ReplyRepository
import java.time.Clock
import java.time.Duration
import java.time.Instant
import org.springframework.stereotype.Component
import org.springframework.transaction.support.TransactionTemplate

// 분류의 끝을 저장한다. 사람이 답해야 하면 질문을 남기고, 아니면 결과를 댓글로 알린다. 이슈에 달 댓글도 같은 트랜잭션에 적어, 라벨이나 댓글이 빠지거나 두 번 달리지 않게 한다.
@Component
@ConditionalOnAppMode
@ConditionalOnWorker
class TriageFinisher(
    private val issueTriageRepository: IssueTriageRepository,
    private val issueFlowRepository: IssueFlowRepository,
    private val projectRepository: ProjectRepository,
    private val replyRepository: ReplyRepository,
    private val inquiryDesk: InquiryDesk,
    private val triageCommentWriter: TriageCommentWriter,
    private val outageWaiter: OutageWaiter,
    private val transactionTemplate: TransactionTemplate,
    private val clock: Clock,
) {
    // DB에 잠시 연결하지 못하면 기다렸다가 저장한다. 쓴 비용을 잃지 않게 한다.
    fun finish(claimed: ClaimedTriage, outcome: TriageOutcome) {
        val id: TriageId = claimed.triage.id
        outageWaiter.save(isSaved = { issueTriageRepository.find(id)?.status != TriageStatus.RUNNING }) { save(claimed, outcome, Instant.now(clock)) }
    }

    private fun save(claimed: ClaimedTriage, outcome: TriageOutcome, now: Instant) {
        val id: TriageId = claimed.triage.id
        when (outcome) {
            is TriageOutcome.Classified -> {
                val asks: Boolean = outcome.result.decision.needsPerson && lockAnswerable(claimed.triage)
                issueTriageRepository.complete(id, outcome.result, outcome.spending, now)
                if (asks) ask(claimed.triage, triageCommentWriter.question(outcome.result), triageCommentWriter.note(outcome.result, claimed.triage))
                else comment(claimed.triage, triageCommentWriter.classified(outcome.result), now)
            }
            is TriageOutcome.Failed -> {
                val asks: Boolean = lockAnswerable(claimed.triage)
                issueTriageRepository.fail(id, outcome.reason, outcome.spending, now)
                reportFailure(claimed.triage, asks, now)
            }
            is TriageOutcome.Dropped -> issueTriageRepository.close(id, outcome.reason, now)
            is TriageOutcome.Retry -> issueTriageRepository.postpone(id, outcome.reason, outcome.until, counts = true, outcome.spending, now)
            is TriageOutcome.Postponed -> {
                issueTriageRepository.postpone(id, outcome.reason, outcome.until, counts = false, outcome.spending, now)
                if (outcome.isLimit) issueTriageRepository.postponeAll(outcome.reason, outcome.until)
            }
        }
    }

    // 답하면 다시 분류할 수 있는지. 분류하는 사이에 이슈 자동 처리를 껐거나, 껐다가 다시 켰으면 아니다. 끄는 쪽(IssueFlowWriter)과 같은 순서로 프로젝트부터 잠근다.
    private fun lockAnswerable(triage: IssueTriage): Boolean {
        val projectId: ProjectId = checkNotNull(triage.repository.projectId)
        projectRepository.lock(projectId)
        return issueFlowRepository.findPolicy(projectId).since?.isAfter(triage.createdAt) == false
    }

    private fun reportFailure(triage: IssueTriage, asks: Boolean, now: Instant) =
        if (asks) ask(triage, triageCommentWriter.failedQuestion(), note = null) else comment(triage, triageCommentWriter.failed(), now)

    private fun ask(triage: IssueTriage, content: InquiryContent, note: String?) {
        inquiryDesk.ask(InquiryDraft(InquirySubject.Triage(triage.id), triage.repository, triage.issueNumber, content, note = note))
    }

    // 이슈마다 하나만 단다.
    private fun comment(triage: IssueTriage, body: String, now: Instant) =
        replyRepository.appendIfAbsent(Reply.once("triage:${triage.id.value}", triage.repository, triage.issueNumber, body, now))

    // 서버가 끝을 저장하지 못한 채 멈춘 것을 다시 기다리게 한다. 새로 시작하기 전에, 분류하는 thread만 부른다.
    // 멈춘 것도 한 번 시도한 것으로 센다. 분류할 때마다 서버를 멈추게 하는 이슈일 수 있어, 정한 횟수에 닿으면 사람에게 알린다.
    fun releaseInterrupted() = transactionTemplate.executeWithoutResult {
        val now: Instant = Instant.now(clock)
        issueTriageRepository.findRunning().forEach { triage ->
            if (triage.attempts < IssueTriager.MAX_ATTEMPTS) {
                issueTriageRepository.release(triage.id, "분류하는 중에 서버가 멈췄습니다. 다시 분류합니다.", now.plus(RETRY_WAIT), now)
            } else {
                val asks: Boolean = lockAnswerable(triage)
                issueTriageRepository.giveUp(triage.id, "${IssueTriager.MAX_ATTEMPTS}번 시도했지만 끝내지 못했습니다. 마지막에는 분류하는 중에 서버가 멈췄습니다.", now)
                reportFailure(triage, asks, now)
            }
        }
    }

    companion object {
        private val RETRY_WAIT: Duration = Duration.ofMinutes(1)
    }
}
