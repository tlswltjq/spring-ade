package com.ade.storage

import com.ade.ConditionalOnWorker
import com.ade.domain.AgentNotStartedException
import com.ade.domain.AgentResult
import com.ade.domain.CancelSignal
import com.ade.domain.IssueClassifier
import com.ade.domain.ResourceCredentials
import com.ade.domain.TriageJob
import com.ade.domain.rethrowIfInterrupted
import org.springframework.stereotype.Component
import tools.jackson.databind.json.JsonMapper

// Claude Code를 도구 없이 한 번 실행해 이슈를 분류한다. 작업과 같은 구독이나 API key를 쓴다.
@Component
@ConditionalOnWorker
class ClaudeCliIssueClassifier(
    launcher: AgentLauncher,
    private val bareLauncher: BareLauncher,
    credentials: ResourceCredentials,
    jsonMapper: JsonMapper,
) : IssueClassifier {
    private val claude = ClaudeCliAgentRunner(launcher, credentials, jsonMapper)

    override fun classify(job: TriageJob): AgentResult = claude.run(
        ClaudeCall(
            name = "triage=${job.id.value}",
            agent = job.assignment.agent.profile,
            resource = job.assignment.reservation.resource,
            tools = emptyList(),
            prompt = job.prompt,
            cancel = CancelSignal(),
        ),
    ) { command, environment ->
        try {
            bareLauncher.startBare(job, job.image, command, environment)
        } catch (e: Exception) {
            rethrowIfInterrupted(e)
            throw AgentNotStartedException(e)
        }
    }
}
