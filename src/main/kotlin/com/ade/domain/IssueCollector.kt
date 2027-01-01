package com.ade.domain

import com.ade.ConditionalOnAppMode
import com.ade.ConditionalOnWorker
import com.ade.storage.FiledIssueRepository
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
    private val filedIssueRepository: FiledIssueRepository,
    private val issueTracker: IssueTracker,
    private val issueTitles: IssueTitles,
    private val projectGate: ProjectGate,
    private val identity: GitHubAppIdentity,
    private val transactionTemplate: TransactionTemplate,
    private val clock: Clock,
) {
    private val log: Logger = LoggerFactory.getLogger(javaClass)

    fun collect() = projectCatalog.findReady().forEach { repository ->
        try {
            val projectId: ProjectId = repository.projectId ?: return@forEach
            issueFlowRepository.findPolicy(projectId).since?.let { collect(repository.ref, projectId, it) }
        } catch (e: Exception) {
            rethrowIfInterrupted(e)
            // 1분마다 되풀이될 수 있어 stack trace는 남기지 않는다.
            log.warn("새 이슈를 찾지 못했다. 나중에 다시 한다: repo={}, {}", repository.name, e.toString())
        }
    }

    private fun collect(repository: RepositoryRef, projectId: ProjectId, enabledAt: Instant) {
        val opened: List<OpenIssue> = issueTracker.findOpenSince(repository, enabledAt.minus(CLOCK_SKEW))
        issueTitles.remember(repository, opened.associate { it.number to it.title })
        val numbers: List<Int> = opened.map { it.number }
        val known: Set<Int> = issueTriageRepository.findKnown(projectId, numbers)
        val collected: List<Int> = transactionTemplate.execute {
            // GitHub를 읽는 사이에 프로젝트를 멈추거나 설정을 껐을 수 있다. 설정을 저장하는 쪽도 프로젝트를 잠근다.
            val since: Instant? = if (projectGate.lockReady(repository)) issueFlowRepository.findPolicy(projectId).since else null
            val now: Instant = Instant.now(clock)
            if (since == null) return@execute emptyList()
            // 분류하는 사이에 껐다가 다시 켰으면, 그 분류가 실패해 다시 기다리는 것이 있을 수 있다.
            issueTriageRepository.dropWaiting(projectId, IssueTriage.TURNED_OFF, before = since)
            // 목표와 목표에서 나눈 이슈는 이미 할 일이 정해져 있다.
            val planned: Set<Int> = goalRepository.findCreated(projectId, numbers).keys
            val unplanned: List<OpenIssue> = opened.filter { it.number !in planned && isNew(it, since) }
            // 분류하기 전이나 답을 기다리는 사이에 닫혔다가 다시 열렸다.
            issueTriageRepository.reviveClosed(projectId, unplanned.filter { it.number in known }.map { it.number }, startedBefore = now.minus(REVIVE_OUTSIDE_AFTER), now)
            // ADE가 만들고 있는 이슈는 번호를 저장하기 전에 목록에 먼저 보일 수 있다. 그동안은 ADE의 이름으로 등록됐지만 번호를 모르는 이슈를 접수하지 않는다. 멈춘 목표의 이슈도 GoalCleaner가 찾을 때까지 기다린다.
            val isPublishing: Boolean = goalRepository.isPublishing(projectId, endedSince = now.minus(GoalCleaner.GIVE_UP_AFTER)) || filedIssueRepository.isPublishing(projectId)
            // 목록을 읽은 뒤에 번호를 저장했을 수 있어 다시 읽는다.
            val filed: Set<Int> = filedIssueRepository.findNumbers(projectId, numbers)
            val due: List<OpenIssue> = unplanned.filter { it.number !in known && (it.number in filed || !(isPublishing && isServer(it))) }
            // 먼저 등록한 것부터 접수한다.
            due.sortedBy { it.number }.forEach { issueTriageRepository.appendIfAbsent(projectId, repository.name, it, trusted = it.author.trusted || it.number in filed, now) }
            due.map { it.number }
        }.orEmpty()
        if (collected.isNotEmpty()) log.info("새 이슈를 접수했다: repo={}, issues={}", repository.name, collected)
    }

    // 어느 App이 등록했는지 GitHub가 알려 주지 않은 것도 ADE의 것일 수 있다.
    private fun isServer(issue: OpenIssue): Boolean = issue.author.isBot && (issue.appId == null || issue.appId == identity.id)

    private fun isNew(issue: OpenIssue, since: Instant): Boolean = !issue.createdAt.isBefore(since.minus(CLOCK_SKEW))

    companion object {
        // 설정을 켠 시각은 이 서버의 시계고 이슈를 등록한 시각은 GitHub의 시계다. 켠 직후의 이슈를 놓치지 않을 만큼 앞의 것도 접수한다.
        private val CLOCK_SKEW: Duration = Duration.ofMinutes(1)

        // 외부인의 이슈는 하루에 정한 수까지만 분류한다(TriageLimits). 다시 연 것도 그 안에 들게 한다.
        private val REVIVE_OUTSIDE_AFTER: Duration = Duration.ofDays(1)
    }
}
