package com.ade.domain

import java.math.BigDecimal
import java.time.Duration

// 작업을 맡을 에이전트 하나. 설정 ade.agent에서 만든다(AdeConfiguration).
class AgentProfile(
    val name: String,
    val executor: AgentExecutor,
    // 실행기가 받는 모델 이름.
    val model: String,
    // 실행에 쓰는 자원(AgentResource)의 이름.
    val resourceName: String,
    // agent에 맡기는 역할. prompt의 맨 앞에 넣는다. 없으면 넣지 않는다.
    val role: String?,
    // 묻지 않고 쓰게 할 도구. Claude Code의 표기다. 예: Edit, Bash(./gradlew *). 여기에 없는 것은 거절한다.
    val allowedTools: List<String>,
    // 한 번 실행하는 시간의 상한. 넘기면 멈춘다.
    val timeLimit: Duration,
    // 한 번 실행하는 추정 비용의 상한. 구독이면 실제 청구액이 아니라 가격표로 계산한 값이다.
    val budgetUsd: BigDecimal,
) {
    init {
        require(name.isNotBlank()) { "ade.agent의 name이 비어 있습니다." }
        require(model.isNotBlank()) { "ade.agent의 model이 비어 있습니다." }
        require(resourceName.isNotBlank()) { "ade.agent의 resource가 비어 있습니다." }
        require(allowedTools.isNotEmpty()) { "ade.agent의 allowed-tools가 비어 있습니다." }
        require(timeLimit.isPositive) { "ade.agent의 time-limit은 0보다 커야 합니다." }
        require(budgetUsd.signum() > 0) { "ade.agent의 budget-usd는 0보다 커야 합니다." }
    }
}

// 에이전트를 실행하는 프로그램과, 그 프로그램에 쓸 수 있는 자원의 종류.
enum class AgentExecutor(
    val resourceTypes: Set<ResourceType>,
) {
    // Claude Code CLI(claude -p).
    CLAUDE_CLI(setOf(ResourceType.CLAUDE_SUBSCRIPTION, ResourceType.ANTHROPIC_API_KEY)),
}
