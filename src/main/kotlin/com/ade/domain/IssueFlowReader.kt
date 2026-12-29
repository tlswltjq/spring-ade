package com.ade.domain

import com.ade.ConditionalOnAppMode
import com.ade.storage.IssueFlowRepository
import com.ade.storage.IssueTriageRepository
import java.time.Clock
import java.time.Duration
import java.time.Instant
import org.springframework.stereotype.Component

// 이슈 자동 처리의 설정과 최근 분류 결과를 읽는다. 볼 수 있는 프로젝트인지는 부르는 쪽이 ProjectAccess로 먼저 확인한다.
@Component
@ConditionalOnAppMode
class IssueFlowReader(
    private val issueFlowRepository: IssueFlowRepository,
    private val issueTriageRepository: IssueTriageRepository,
    private val issueTitles: IssueTitles,
    private val readOnlyAgentRegistrar: ReadOnlyAgentRegistrar,
    private val agentReader: AgentReader,
    private val triageLimits: TriageLimits,
    private val clock: Clock,
) {
    fun read(project: Project): IssueFlow {
        val recent: List<IssueTriage> = issueTriageRepository.findRecent(project.id, IssueFlow.MAX_RECENT)
        val titles: Map<Int, String> = issueTitles.findAll(project.ref, recent.map { it.issueNumber })
        return IssueFlow(
            project = project,
            policy = issueFlowRepository.findPolicy(project.id),
            obstacle = findObstacle(project),
            isAutoReady = IssueFlowWriter.AUTO_READY,
            recent = recent.map { TriagedIssue(it, titles[it.issueNumber]) },
            startedLastDay = issueTriageRepository.countStartedSince(project.id, Instant.now(clock).minus(DAY)),
            perDay = triageLimits.perDay,
        )
    }

    // 이 프로젝트의 이슈를 분류할 수 없는 이유. 분류할 수 있으면 null이다. 설정을 저장할 때(IssueFlowWriter)도 같은 기준으로 확인한다.
    fun findObstacle(project: Project): IssueFlowObstacle? {
        val name: String? = readOnlyAgentRegistrar.findAuthor(project)
        val author: RegisteredAgent = name?.let { agentReader.findForTask(it) } ?: return IssueFlowObstacle(IssueFlowObstacle.Kind.NO_AGENT, name)
        return if (author.profile.executor == AgentExecutor.CLAUDE_CLI) null else IssueFlowObstacle(IssueFlowObstacle.Kind.NOT_CLAUDE_CODE, name)
    }

    companion object {
        private val DAY: Duration = Duration.ofDays(1)
    }
}
