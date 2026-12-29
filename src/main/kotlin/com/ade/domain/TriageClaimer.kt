package com.ade.domain

import com.ade.ConditionalOnAppMode
import com.ade.ConditionalOnWorker
import com.ade.storage.IssueTriageRepository
import com.ade.storage.ProjectRepository
import java.math.BigDecimal
import java.time.Clock
import java.time.Duration
import java.time.Instant
import org.springframework.stereotype.Component
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.TransactionDefinition
import org.springframework.transaction.support.TransactionTemplate

// 기다리는 이슈를 하나 꺼내 분류를 시작한 것으로 적고 자원을 예약한다.
@Component
@ConditionalOnAppMode
@ConditionalOnWorker
class TriageClaimer(
    private val issueTriageRepository: IssueTriageRepository,
    private val projectRepository: ProjectRepository,
    private val projectCatalog: ProjectCatalog,
    private val readOnlyAgentRegistrar: ReadOnlyAgentRegistrar,
    private val agentReader: AgentReader,
    private val resourceReserver: ResourceReserver,
    private val projectGate: ProjectGate,
    private val triageLimits: TriageLimits,
    private val clock: Clock,
    transactionManager: PlatformTransactionManager,
) {
    // 자원을 잠근 뒤에, 그 전에 끝난 예약을 보아야 한다(TaskClaimer와 같다).
    private val transactionTemplate = TransactionTemplate(transactionManager).apply { isolationLevel = TransactionDefinition.ISOLATION_READ_COMMITTED }

    // 지금 분류할 수 있는 이슈가 없으면 null이다.
    fun claim(): ClaimedTriage? {
        val now: Instant = Instant.now(clock)
        val due: List<ProjectId> = issueTriageRepository.findDueProjects(now)
        if (due.isEmpty()) return null
        val repositories: Map<ProjectId?, TargetRepository> = projectCatalog.findReady().associateBy { it.projectId }
        for (projectId: ProjectId in due) {
            val repository: TargetRepository = repositories[projectId] ?: continue
            val agent: RegisteredAgent = findAgent(projectId) ?: continue
            val triage: IssueTriage = findNext(projectId, now) ?: continue
            transactionTemplate.execute { tryClaim(triage, repository, agent, now) }?.let { return it }
        }
        return null
    }

    // 외부인이 이슈를 많이 등록해도 저장소에 권한이 있는 사람의 이슈를 분류할 몫이 남게 한다.
    private fun findNext(projectId: ProjectId, now: Instant): IssueTriage? {
        val yesterday: Instant = now.minus(DAY)
        val isLeft: Boolean = issueTriageRepository.countStartedSince(projectId, yesterday) < triageLimits.perDay
        val isLeftForOutside: Boolean = isLeft && issueTriageRepository.countStartedSince(projectId, yesterday, onlyOutside = true) < triageLimits.outsidePerDay
        return issueTriageRepository.findNext(projectId, now, startedSince = yesterday, allowsTrusted = isLeft, allowsOutside = isLeftForOutside)
    }

    private fun tryClaim(triage: IssueTriage, repository: TargetRepository, agent: RegisteredAgent, now: Instant): ClaimedTriage? {
        // 목록을 읽은 뒤에 프로젝트가 멈추거나 막혔으면 기다리게 둔다.
        if (!issueTriageRepository.lockWaiting(triage.id) || !projectGate.lockReady(triage.repository)) return null
        return when (val reserved: AsideReservation = resourceReserver.reserveAside(agent)) {
            is AsideReservation.Unavailable -> {
                // 에이전트와 자원은 모든 프로젝트가 함께 쓴다. 초기화될 때를 알면 그때까지 다시 묻지 않는다.
                issueTriageRepository.postponeAll("${reserved.obstacle.reason.description}.", minOf(reserved.obstacle.until ?: now.plus(RETRY), now.plus(MAX_WAIT)))
                null
            }
            is AsideReservation.Reserved -> {
                issueTriageRepository.start(triage.id, reserved.assignment, now)
                ClaimedTriage(triage, repository, reserved.assignment, attempt = triage.attempts + 1)
            }
        }
    }

    // 코드를 쓰는 에이전트의 모델로 분류한다. 짧은 글을 한 번 읽고 답하는 일이라 시간과 금액의 상한은 작게 둔다.
    private fun findAgent(projectId: ProjectId): RegisteredAgent? {
        val project: Project = projectRepository.find(projectId) ?: return null
        val author: RegisteredAgent = readOnlyAgentRegistrar.findAuthor(project)?.let { agentReader.findForTask(it) } ?: return null
        if (author.profile.executor != AgentExecutor.CLAUDE_CLI) return null
        return RegisteredAgent(author.version, author.profile.copy(role = null, timeLimit = TIME_LIMIT, budgetUsd = BUDGET, fallback = null), author.registeredAt)
    }

    companion object {
        private val DAY: Duration = Duration.ofDays(1)
        private val TIME_LIMIT: Duration = Duration.ofMinutes(5)
        private val BUDGET = BigDecimal("0.50")
        private val RETRY: Duration = Duration.ofMinutes(5)

        // 한도가 풀릴 때를 잘못 읽었을 수 있어 가끔 다시 확인한다.
        private val MAX_WAIT: Duration = Duration.ofHours(1)
    }
}

class ClaimedTriage(
    val triage: IssueTriage,
    val repository: TargetRepository,
    val assignment: AgentAssignment,
    // 이번이 몇 번째 호출인지. 1부터 센다.
    val attempt: Int,
)
