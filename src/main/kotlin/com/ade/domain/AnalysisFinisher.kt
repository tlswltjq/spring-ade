package com.ade.domain

import com.ade.storage.AnalysisRepository
import java.time.Clock
import java.time.Duration
import java.time.Instant
import org.springframework.stereotype.Component
import org.springframework.transaction.annotation.Transactional

// 분석을 끝낸다. 상태, 쓴 것, 제안을 한 트랜잭션에 저장한다. 제안 없이 끝난 분석이나 끝나지 않은 분석의 제안은 생기지 않는다.
@Component
class AnalysisFinisher(
    private val analysisRepository: AnalysisRepository,
    private val issueReporter: IssueReporter,
    private val runMetrics: RunMetrics,
    private val outageWaiter: OutageWaiter,
    private val clock: Clock,
) {
    // DB에 닿지 않으면 기다린다. 모델의 답은 아직 memory에만 있다. 기다린 시간은 분석한 시간이 아니다.
    fun finish(claimed: ClaimedAnalysis, result: AnalysisResult) {
        val finishedAt: Instant = Instant.now(clock)
        outageWaiter.save(isSaved = { analysisRepository.lockRunning(claimed.analysis.id) == null }) { save(claimed, result, finishedAt) }
    }

    private fun save(claimed: ClaimedAnalysis, result: AnalysisResult, finishedAt: Instant) {
        // 이 뒤로는 취소를 받지 못한다. 이미 받았으면 제안을 냈어도 CANCELED다.
        val canceled: Boolean = checkNotNull(analysisRepository.lockRunning(claimed.analysis.id)) { "실행 중인 분석이 아닙니다: ${claimed.analysis.id.value}" }
        val status: AnalysisStatus = when {
            canceled -> AnalysisStatus.CANCELED
            result.plan == null -> AnalysisStatus.FAILED
            else -> AnalysisStatus.SUCCEEDED
        }
        // 모델을 부르지 않았으면 아무것도 쓰지 않은 것이다.
        val charged = claimed.assignment.reservation.charge(result.usage, started = result.usage != null)
        analysisRepository.finish(claimed.analysis.id, status, result, charged, finishedAt)
        if (status == AnalysisStatus.SUCCEEDED) result.plan?.let { analysisRepository.appendPlan(claimed.analysis.id, it) }
        issueReporter.ended(claimed.analysis.id)
        val outcome: AgentOutcome = when (status) {
            AnalysisStatus.SUCCEEDED -> AgentOutcome.SUCCEEDED
            AnalysisStatus.CANCELED -> AgentOutcome.CANCELED
            else -> AgentOutcome.FAILED
        }
        val took: Duration = Duration.between(claimed.startedAt, finishedAt)
        runMetrics.finished(FinishedRun(RunKind.ANALYSIS, claimed.assignment.reservation.resource, outcome, took, result.usage))
    }

    // RUNNING으로 남은 분석을 INTERRUPTED로, 취소를 받은 것은 CANCELED로 끝내고 그 수를 돌려준다. 쓴 양을 모르므로 예약한 금액을 모두 쓴 것으로 적는다.
    // 분석을 실행하는 thread는 하나다. 서버를 켤 때나 그 thread가 새로 꺼내기 전에 부르면, RUNNING인 것은 서버가 멈췄거나 끝을 저장하지 못한 것이다.
    @Transactional
    fun finishInterrupted(): Int {
        val running: List<Analysis> = analysisRepository.find(AnalysisStatus.RUNNING)
        if (running.isEmpty()) return 0
        val interrupted: Int = analysisRepository.interruptRunning("분석하는 중에 서버가 멈췄거나 결과를 저장하지 못했습니다.", Instant.now(clock))
        running.forEach { issueReporter.ended(it.id) }
        return interrupted
    }
}
