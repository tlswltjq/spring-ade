package com.ade.domain

import com.ade.ConditionalOnAppMode
import java.math.BigDecimal
import java.time.Duration
import org.springframework.stereotype.Component

// 프로젝트의 이슈를 분류할 에이전트를 정한다. 코드를 작성하는 에이전트의 모델과 자원을 쓴다.
@Component
@ConditionalOnAppMode
class TriageAgentChooser(
    private val readOnlyAgentRegistrar: ReadOnlyAgentRegistrar,
    private val agentReader: AgentReader,
    private val agentResources: AgentResources,
) {
    // 분류할 수 없으면 null이다. 이유는 findObstacle이 알려 준다.
    fun find(project: Project): RegisteredAgent? = findAuthor(project)?.let { triager(it) }?.takeIf { findObstacle(project) == null }

    // 이 프로젝트의 이슈를 분류할 수 없는 이유. 분류할 수 있으면 null이다.
    fun findObstacle(project: Project): IssueFlowObstacle? {
        val name: String? = readOnlyAgentRegistrar.findAuthor(project)
        val author: RegisteredAgent = findAuthor(project) ?: return IssueFlowObstacle(IssueFlowObstacle.Kind.NO_AGENT, name)
        if (author.profile.executor != AgentExecutor.CLAUDE_CLI) return IssueFlowObstacle(IssueFlowObstacle.Kind.NOT_CLAUDE_CODE, name)
        return try {
            agentResources.findFor(triager(author).profile)
            null
        } catch (_: AgentRejectedException) {
            IssueFlowObstacle(IssueFlowObstacle.Kind.NO_RESOURCE, name)
        }
    }

    private fun findAuthor(project: Project): RegisteredAgent? = readOnlyAgentRegistrar.findAuthor(project)?.let { agentReader.findForTask(it) }

    // 짧은 글을 한 번 읽고 답하는 일이라 시간과 금액의 상한은 작게 둔다.
    private fun triager(author: RegisteredAgent) =
        RegisteredAgent(author.version, author.profile.copy(role = null, timeLimit = TIME_LIMIT, budgetUsd = BUDGET, fallback = null), author.registeredAt)

    companion object {
        private val TIME_LIMIT: Duration = Duration.ofMinutes(5)
        private val BUDGET = BigDecimal("0.50")
    }
}
