package com.ade.storage

import com.ade.ConditionalOnWorker
import com.ade.domain.AgentExecutor
import com.ade.domain.AgentJob
import com.ade.domain.AgentResult
import com.ade.domain.AgentRunner
import com.ade.domain.ModelPrices
import com.ade.domain.ResourceCredentials
import org.springframework.stereotype.Component
import tools.jackson.databind.json.JsonMapper

// 에이전트의 실행기에 맞는 CLI로 실행한다.
@Component
@ConditionalOnWorker
class CliAgentRunner(
    launcher: AgentLauncher,
    credentials: ResourceCredentials,
    modelPrices: ModelPrices,
    jsonMapper: JsonMapper,
    codexLogins: CodexLogins,
) : AgentRunner {
    private val claude = ClaudeCliAgentRunner(launcher, credentials, jsonMapper)
    private val codex = CodexCliAgentRunner(launcher, credentials, modelPrices, jsonMapper, codexLogins)

    override fun run(job: AgentJob): AgentResult = when (job.assignment.agent.profile.executor) {
        AgentExecutor.CLAUDE_CLI -> claude.run(job)
        AgentExecutor.CODEX_CLI -> codex.run(job)
        // 작업은 이 실행기의 에이전트에 맡길 수 없다(AgentReader).
        AgentExecutor.SPRING_AI -> throw IllegalArgumentException("작업을 맡지 않는 실행기다")
    }
}
