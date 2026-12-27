package com.ade.domain

import java.math.BigDecimal
import java.time.Duration

// 서버가 스스로 등록하는 기본 에이전트의 내용(DefaultAgentRegistrar). 등록한 뒤에는 다른 에이전트와 같아, 사람이 화면에서 고친다.
object StarterAgents {
    // 설정에 기본 에이전트의 이름(ade.default-agent, ade.default-analyst)을 적지 않았을 때의 이름.
    const val TASK_NAME = "basic"
    const val ANALYST_NAME = "basic-analyst"

    // 작업을 맡을 것. 앞의 것부터 맞는 자원이 있는지 본다.
    fun forTask(name: String): List<AgentProfile> = listOf(
        profile(name, AgentExecutor.CLAUDE_CLI, "claude-sonnet-5-6", Duration.ofMinutes(60), BigDecimal(5)),
        profile(name, AgentExecutor.CODEX_CLI, "gpt-6.2-sol", Duration.ofMinutes(60), BigDecimal(5)),
    )

    fun forAnalysis(name: String): List<AgentProfile> =
        listOf(profile(name, AgentExecutor.SPRING_AI, "claude-sonnet-5-6", Duration.ofMinutes(15), BigDecimal(1)))

    private fun profile(name: String, executor: AgentExecutor, model: String, timeLimit: Duration, budgetUsd: BigDecimal) =
        AgentProfile(name, executor, model, role = null, executor.defaultTools, ResourceSelection(SelectionMode.AUTOMATIC, emptyList()), timeLimit, budgetUsd)
}
