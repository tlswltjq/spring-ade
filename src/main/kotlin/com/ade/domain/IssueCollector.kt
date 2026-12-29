package com.ade.domain

import com.ade.ConditionalOnAppMode
import com.ade.ConditionalOnWorker
import com.ade.storage.GoalRepository
import com.ade.storage.IssueFlowRepository
import com.ade.storage.IssueTriageRepository
import java.time.Clock
import java.time.Duration
import java.time.Instant
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Component
import org.springframework.transaction.support.TransactionTemplate

// 이슈 자동 처리를 켠 프로젝트에서 새로 등록된 이슈를 찾아 분류할 것으로 접수한다. 어디서 등록했는지는 구분하지 않는다.
@Component
@ConditionalOnAppMode
@ConditionalOnWorker
class IssueCollector(
    private val projectCatalog: ProjectCatalog,
    private val issueFlowRepository: IssueFlowRepository,
    private val issueTriageRepository: IssueTriageRepository,
    private val goalRepository: GoalRepository,
    private val issueTracker: IssueTracker,
    private val issueTitles: IssueTitles,
    private val projectGate: ProjectGate,
    private val transactionTemplate: TransactionTemplate,
    private val clock: Clock,
) {
    private val log: Logger = LoggerFactory.getLogger(javaClass)

    fun collect() = projectCatalog.findReady().forEach { repository ->
        try {
            if (repository.projectId != null && issueFlowRepository.findPolicy(repository.projectId).since != null) collect(repository.ref, repository.projectId)
        } catch (e: Exception) {
            rethrowIfInterrupted(e)
            // 1분마다 되풀이될 수 있어 stack trace는 남기지 않는다.
            log.warn("새 이슈를 찾지 못했다. 나중에 다시 한다: repo={}, {}", repository.name, e.toString())
        }
    }

    private fun collect(repository: RepositoryRef, projectId: ProjectId) {
        val opened: List<OpenIssue> = issueTracker.findOpen(repository)
        issueTitles.remember(repository, opened.associate { it.number to it.title })
        val numbers: List<Int> = opened.map { it.number }
        val known: Set<Int> = issueTriageRepository.findKnown(projectId, numbers)
        // 목표와 목표에서 나눈 이슈는 이미 할 일이 정해져 있다.
        val planned: Set<Int> = goalRepository.findCreated(projectId, numbers).keys
        val fresh: List<OpenIssue> = opened.filter { it.number !in known && it.number !in planned }
        if (fresh.isEmpty()) return
        val collected: List<Int> = transactionTemplate.execute {
            // GitHub를 읽는 사이에 프로젝트를 멈추거나 설정을 껐을 수 있다. 설정을 저장하는 쪽도 프로젝트를 잠근다.
            val since: Instant? = if (projectGate.lockReady(repository)) issueFlowRepository.findPolicy(projectId).since else null
            val now: Instant = Instant.now(clock)
            val due: List<OpenIssue> = if (since == null) emptyList() else fresh.filter { !it.createdAt.isBefore(since.minus(CLOCK_SKEW)) }
            // 먼저 등록한 것부터 접수한다.
            due.sortedBy { it.number }.forEach { issueTriageRepository.appendIfAbsent(projectId, repository.name, it, now) }
            due.map { it.number }
        }.orEmpty()
        if (collected.isNotEmpty()) log.info("새 이슈를 접수했다: repo={}, issues={}", repository.name, collected)
    }

    companion object {
        // 설정을 켠 시각은 이 서버의 시계고 이슈를 등록한 시각은 GitHub의 시계다. 켠 직후의 이슈를 놓치지 않을 만큼 앞의 것도 접수한다.
        private val CLOCK_SKEW: Duration = Duration.ofMinutes(1)
    }
}
