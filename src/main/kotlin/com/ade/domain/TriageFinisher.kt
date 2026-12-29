package com.ade.domain

import com.ade.ConditionalOnAppMode
import com.ade.ConditionalOnWorker
import com.ade.storage.IssueTriageRepository
import com.ade.storage.ReplyRepository
import java.time.Clock
import java.time.Duration
import java.time.Instant
import org.springframework.stereotype.Component
import org.springframework.transaction.support.TransactionTemplate

// 분류의 끝을 저장한다. 이슈에 달 댓글도 같은 트랜잭션에 적어, 라벨이나 댓글이 빠지거나 두 번 달리지 않게 한다.
@Component
@ConditionalOnAppMode
@ConditionalOnWorker
class TriageFinisher(
    private val issueTriageRepository: IssueTriageRepository,
    private val replyRepository: ReplyRepository,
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
                issueTriageRepository.complete(id, outcome.result, outcome.spending, now)
                comment(claimed.triage, triageCommentWriter.classified(outcome.result), now)
            }
            is TriageOutcome.Failed -> {
                issueTriageRepository.fail(id, outcome.reason, outcome.spending, now)
                comment(claimed.triage, triageCommentWriter.failed(), now)
            }
            is TriageOutcome.Dropped -> issueTriageRepository.close(id, outcome.reason, now)
            is TriageOutcome.Retry -> issueTriageRepository.postpone(id, outcome.reason, outcome.until, counts = true, outcome.spending, now)
            is TriageOutcome.Postponed -> {
                issueTriageRepository.postpone(id, outcome.reason, outcome.until, counts = false, outcome.spending, now)
                if (outcome.isLimit) issueTriageRepository.postponeAll(outcome.reason, outcome.until)
            }
        }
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
                issueTriageRepository.giveUp(triage.id, "${IssueTriager.MAX_ATTEMPTS}번 시도했지만 끝내지 못했습니다. 마지막에는 분류하는 중에 서버가 멈췄습니다.", now)
                comment(triage, triageCommentWriter.failed(), now)
            }
        }
    }

    companion object {
        private val RETRY_WAIT: Duration = Duration.ofMinutes(1)
    }
}
