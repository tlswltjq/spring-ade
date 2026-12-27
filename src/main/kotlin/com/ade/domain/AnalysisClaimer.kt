package com.ade.domain

import com.ade.ConditionalOnWorker
import com.ade.storage.AnalysisRepository
import java.time.Clock
import java.time.Duration
import java.time.Instant
import org.springframework.stereotype.Component
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.TransactionDefinition
import org.springframework.transaction.support.TransactionTemplate

// 기다리는 분석을 하나 꺼내 RUNNING으로 바꾸고 자원을 예약한다. 오래 기다린 것부터 보고, 지금 쓸 자원이 없는 분석은 건너뛴다.
@Component
@ConditionalOnWorker
class AnalysisClaimer(
    private val analysisRepository: AnalysisRepository,
    private val projectCatalog: ProjectCatalog,
    private val agentReader: AgentReader,
    private val projectGate: ProjectGate,
    private val issueReporter: IssueReporter,
    private val diskGuard: DiskGuard,
    private val resourceReserver: ResourceReserver,
    private val runMetrics: RunMetrics,
    private val clock: Clock,
    transactionManager: PlatformTransactionManager,
) {
    // 자원을 잠근 뒤에, 그 전에 끝난 예약을 보아야 한다(TaskClaimer와 같다).
    private val transactionTemplate = TransactionTemplate(transactionManager).apply { isolationLevel = TransactionDefinition.ISOLATION_READ_COMMITTED }

    // 지금 실행할 수 있는 분석이 없거나 디스크가 모자라면 null이다.
    fun claim(): ClaimedAnalysis? {
        if (diskGuard.findShortage() != null) return null
        // 자원이 없는 에이전트. 같은 에이전트의 뒤의 분석은 보지 않는다.
        val waiting: MutableSet<String> = mutableSetOf()
        for (queued: Analysis in analysisRepository.findReady()) {
            if (queued.agentName in waiting) continue
            transactionTemplate.execute { tryClaim(queued, waiting) }?.let { return it }
        }
        return null
    }

    // 상태를 바꾸는 것이 곧 예약이다. 이미 꺼냈거나 실행할 수 없으면 null이다.
    private fun tryClaim(queued: Analysis, waiting: MutableSet<String>): ClaimedAnalysis? {
        // 목록을 읽은 뒤에 프로젝트가 멈추거나 막혔으면 기다리게 둔다.
        if (!analysisRepository.lockQueued(queued.id) || !projectGate.lockReady(queued.repository)) return null
        val now: Instant = Instant.now(clock)
        val repository: TargetRepository = projectCatalog.findFor(queued) ?: run {
            reject(queued.id, "분석할 저장소가 설정(ade.repositories)에서 빠졌습니다.", now)
            return null
        }
        val agent: RegisteredAgent = agentReader.readForAnalysis(queued.agentName)
        val assignment: AgentAssignment? = try {
            resourceReserver.reserve(listOf(agent))
        } catch (e: AgentRejectedException) {
            // 기다려도 실행할 수 없다. 설정이나 에이전트를 고친 뒤 다시 맡기면 된다.
            reject(queued.id, "에이전트(${agent.profile.name})가 쓰는 자원의 설정이 바뀌어 실행할 수 없습니다. 자원의 설정(ade.resources)을 확인해 주세요.", now)
            return null
        }
        if (assignment == null) {
            waiting += queued.agentName
            return null
        }
        // 시작한 때(now)보다 뒤에 읽는다. 그 전에 한 답은 빠지지 않는다(AnalysisContinuer).
        val earlier: List<QuestionRecord> = analysisRepository.findEarlierAnswers(queued.repository, queued.issueNumber, MAX_EARLIER_ANALYSES)
        analysisRepository.start(queued.id, assignment, now)
        runMetrics.started(RunKind.ANALYSIS, Duration.between(queued.createdAt, now))
        return ClaimedAnalysis(queued, repository, assignment, now, earlier)
    }

    private fun reject(id: AnalysisId, reason: String, now: Instant) {
        analysisRepository.reject(id, reason, now)
        issueReporter.ended(id)
    }

    companion object {
        // 묻고 답하기를 되풀이한 이슈라도 모델에 보내는 글이 끝없이 길어지지 않게 한다.
        private const val MAX_EARLIER_ANALYSES = 5
    }
}
