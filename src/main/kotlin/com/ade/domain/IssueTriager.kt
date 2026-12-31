package com.ade.domain

import com.ade.ConditionalOnAppMode
import com.ade.ConditionalOnWorker
import com.ade.storage.InquiryRepository
import java.math.BigDecimal
import java.time.Clock
import java.time.Duration
import java.time.Instant
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Component

// 이슈 하나를 모델로 분류한다. DB에는 쓰지 않고 어떻게 끝났는지 돌려준다(TriageFinisher가 저장한다).
@Component
@ConditionalOnAppMode
@ConditionalOnWorker
class IssueTriager(
    private val issueReader: IssueReader,
    private val issueTracker: IssueTracker,
    private val issueClassifier: IssueClassifier,
    private val triagePromptWriter: TriagePromptWriter,
    private val triageAnswerReader: TriageAnswerReader,
    private val criteriaChecker: CriteriaChecker,
    private val filedIssues: FiledIssues,
    private val inquiryRepository: InquiryRepository,
    private val clock: Clock,
) {
    private val log: Logger = LoggerFactory.getLogger(javaClass)

    // 서버가 멈추는 중이면 InterruptedException이다. 다시 켰을 때 처음부터 한다(TriageFinisher.releaseInterrupted).
    fun triage(claimed: ClaimedTriage): TriageOutcome {
        val material: TriageMaterial = try {
            collect(claimed.triage) ?: return TriageOutcome.Dropped("분류하기 전에 닫히거나 삭제된 이슈입니다.")
        } catch (e: Exception) {
            rethrowIfInterrupted(e)
            log.warn("분류할 이슈를 읽지 못했다: repo={}, issue={}, {}", claimed.repository.name, claimed.triage.issueNumber, e.toString())
            val wait: Duration = maxOf(OUTAGE_WAIT, (e as? GitHubUnavailableException)?.retryAfter ?: Duration.ZERO)
            return TriageOutcome.Postponed("GitHub에서 이슈를 읽지 못했습니다.", Instant.now(clock).plus(wait))
        }
        val result: AgentResult = try {
            issueClassifier.classify(TriageJob(claimed.triage.id, claimed.assignment, claimed.repository.runtime.image, triagePromptWriter.write(material)))
        } catch (e: AgentNotStartedException) {
            log.warn("이슈를 분류할 container를 띄우지 못했다: triage={}", claimed.triage.id.value, e)
            return TriageOutcome.Postponed("이슈를 분류할 container를 실행하지 못했습니다.", Instant.now(clock).plus(OUTAGE_WAIT))
        } catch (e: Exception) {
            rethrowIfInterrupted(e)
            // 예외 메시지에는 경로 같은 값이 섞일 수 있어 로그에만 남긴다. 얼마나 썼는지 모르므로 예약한 만큼 쓴 것으로 센다.
            log.error("이슈를 분류하지 못했다: triage={}", claimed.triage.id.value, e)
            return retryOrFail(claimed, "이슈를 분류하는 중에 오류가 났습니다.", OUTAGE_WAITS, TriageSpending(null, claimed.assignment.reservation.charge(usage = null, started = true)))
        }
        val spending = TriageSpending.of(claimed.assignment.reservation, result)
        return when (result.outcome) {
            AgentOutcome.SUCCEEDED -> read(claimed, result, material, spending)
            AgentOutcome.LIMIT_EXCEEDED -> TriageOutcome.Postponed("구독이나 API의 사용 한도에 도달했습니다.", untilReset(result), spending, isLimit = true)
            // 다시 해도 같은 글을 읽는다.
            AgentOutcome.BUDGET_EXCEEDED -> TriageOutcome.Failed(result.failureReason ?: "비용 상한을 넘겼습니다.", spending)
            else -> retryOrFail(claimed, result.failureReason ?: "이슈를 분류하는 중에 오류가 났습니다.", OUTAGE_WAITS, spending)
        }
    }

    // 닫혔거나 없으면 null이다.
    private fun collect(triage: IssueTriage): TriageMaterial? {
        val opened: List<OpenIssue> = issueTracker.findOpen(triage.repository)
        if (opened.none { it.number == triage.issueNumber } && issueTracker.find(triage.repository, triage.issueNumber) == null) return null
        val issue: Issue = issueReader.find(triage.repository, triage.issueNumber) ?: return null
        return TriageMaterial(
            triage.repository.name, issue, issueTracker.findReadme(triage.repository), opened.filter { it.number != issue.number }.take(MAX_LISTED), issueTracker.findRecentlyClosed(triage.repository),
            triage.dropStaleCriteria(inquiryRepository.findAll(InquirySubject.Triage(triage.id))).filter { it.answer != null },
            issueTracker.findIntent(triage.repository),
            isWrittenByAgent = filedIssues.find(triage.repository, triage.issueNumber)?.source is IssueSource.Work,
        )
    }

    private fun read(claimed: ClaimedTriage, result: AgentResult, material: TriageMaterial, spending: TriageSpending): TriageOutcome = try {
        val answer: TriageResult = triageAnswerReader.read(result.finalResponse, material.known, hasIntent = material.intent != null)
        TriageOutcome.Classified(criteriaChecker.check(claimed.triage, material, answer), spending)
    } catch (e: MalformedTriageException) {
        // 이슈에 숨은 지시를 따랐을 수도 있다. 응답은 로그에만 남긴다.
        log.warn("분류한 답을 읽지 못했다: triage={}, {}, response={}", claimed.triage.id.value, e.reason, result.finalResponse.orEmpty().take(1000))
        retryOrFail(claimed, "AI의 답을 읽을 수 없습니다. ${e.reason}", ANSWER_WAITS, spending)
    }

    private fun retryOrFail(claimed: ClaimedTriage, reason: String, waits: List<Duration>, spending: TriageSpending): TriageOutcome =
        if (claimed.attempt >= MAX_ATTEMPTS) TriageOutcome.Failed(reason, spending)
        else TriageOutcome.Retry(reason, Instant.now(clock).plus(waits[claimed.attempt - 1]), spending)

    private fun untilReset(result: AgentResult): Instant {
        val now: Instant = Instant.now(clock)
        val reset: Instant? = result.quotas.filter { it.status == "rejected" || (it.lastUtilization ?: BigDecimal.ZERO) >= BigDecimal.ONE }.mapNotNull { it.resetsAt }.maxOrNull()
        return reset?.takeIf { it > now } ?: now.plus(LIMIT_WAIT)
    }

    companion object {
        // 답을 읽지 못하거나 오류가 난 것은 이만큼까지만 다시 한다.
        const val MAX_ATTEMPTS = 3

        // 중복을 찾을 때 보여 줄 열린 이슈의 수. 최근에 등록한 것부터다.
        private const val MAX_LISTED = 200

        // 다시 하기 전에 기다리는 시간. 답의 형식만 틀렸으면 곧바로 다시 묻고, 모델의 오류면 장애가 끝날 만큼 기다린다.
        private val ANSWER_WAITS: List<Duration> = listOf(Duration.ofMinutes(1), Duration.ofMinutes(1))
        private val OUTAGE_WAITS: List<Duration> = listOf(Duration.ofMinutes(5), Duration.ofHours(1))
        private val OUTAGE_WAIT: Duration = Duration.ofMinutes(5)
        private val LIMIT_WAIT: Duration = Duration.ofHours(1)
    }
}

// 분류가 어떻게 끝났는지.
sealed interface TriageOutcome {
    class Classified(val result: TriageResult, val spending: TriageSpending) : TriageOutcome

    // 모델을 호출했지만 결과를 얻지 못했다. 다시 한다.
    class Retry(val reason: String, val until: Instant, val spending: TriageSpending) : TriageOutcome

    // 모델과 상관없는 이유로 하지 못했다. 다시 하되 호출한 횟수에 넣지 않는다. isLimit면 다른 이슈도 그때까지 기다린다.
    class Postponed(val reason: String, val until: Instant, val spending: TriageSpending = TriageSpending.NONE, val isLimit: Boolean = false) : TriageOutcome

    // 여러 번 해도 결과를 얻지 못했다. 사람이 분류한다.
    class Failed(val reason: String, val spending: TriageSpending) : TriageOutcome

    // 분류할 필요가 없어졌다.
    class Dropped(val reason: String) : TriageOutcome
}

// 한 번 분류하며 쓴 금액.
class TriageSpending(
    // CLI가 가격표로 계산한 추정이다. 모르면 없다.
    val estimatedUsd: BigDecimal?,
    // 예산에서 뺄 금액. 예산이 없는 자원(구독)이면 없다.
    val chargedUsd: BigDecimal?,
) {
    companion object {
        val NONE = TriageSpending(null, null)

        fun of(reservation: Reservation, result: AgentResult) = TriageSpending(
            estimatedUsd = result.usage?.models.orEmpty().mapNotNull { it.estimatedCostUsd }.takeIf { it.isNotEmpty() }?.fold(BigDecimal.ZERO, BigDecimal::add),
            chargedUsd = reservation.charge(result),
        )
    }
}
