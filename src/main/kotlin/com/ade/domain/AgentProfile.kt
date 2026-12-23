package com.ade.domain

// 작업을 맡을 에이전트 하나. 설정 ade.agent에서 만든다(AdeConfiguration).
class AgentProfile(
    val name: String,
    val executor: AgentExecutor,
    // 실행기가 받는 모델 이름.
    val model: String,
    // 실행에 쓰는 계정에 붙인 이름. 인증 정보는 AgentCredential에 따로 둔다.
    val resourceName: String,
    val billing: BillingType,
) {
    init {
        require(name.isNotBlank()) { "ade.agent의 name이 비어 있습니다." }
        require(model.isNotBlank()) { "ade.agent의 model이 비어 있습니다." }
        require(resourceName.isNotBlank()) { "ade.agent의 resource가 비어 있습니다." }
    }
}

// 에이전트를 실행할 때 쓰는 인증 정보. AgentProfile은 DB에 남기므로 나눠 둔다.
class AgentCredential(
    val value: String,
) {
    init {
        require(value.isNotBlank()) { "ade.agent의 credential이 비어 있습니다." }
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
