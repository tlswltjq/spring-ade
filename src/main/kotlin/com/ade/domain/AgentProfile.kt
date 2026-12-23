package com.ade.domain

// 작업을 맡을 에이전트 하나. 설정 ade.agent에서 만든다(AdeConfiguration).
class AgentProfile(
    val name: String,
    val executor: AgentExecutor,
    // 실행기가 받는 모델 이름.
    val model: String,
    // 실행에 쓰는 로그인의 이름. 로그인 정보는 담지 않는다.
    val resourceName: String,
    val billing: BillingType,
) {
    init {
        require(name.isNotBlank()) { "ade.agent의 name이 비어 있습니다." }
        require(model.isNotBlank()) { "ade.agent의 model이 비어 있습니다." }
        require(resourceName.isNotBlank()) { "ade.agent의 resource가 비어 있습니다." }
    }
}

// 에이전트를 실행하는 프로그램.
enum class AgentExecutor {
    // Claude Code CLI(claude -p).
    CLAUDE_CLI,
}

// 실행 비용을 내는 방식.
enum class BillingType {
    SUBSCRIPTION,
    API_KEY,
}
