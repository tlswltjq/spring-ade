package com.ade.domain

import java.math.BigDecimal
import java.time.Duration
import java.time.Instant

// 작업을 맡을 에이전트의 내용. 맞지 않는 값이면 IllegalArgumentException이다. 자원이 등록되어 있는지는 AgentResources가, 실행기에 맞는지는 AgentRegistrar가 본다.
data class AgentProfile(
    val name: String,
    val executor: AgentExecutor,
    // 실행기가 받는 모델 이름.
    val model: String,
    // agent에 맡기는 역할. prompt의 맨 앞에 넣는다. 없으면 넣지 않는다.
    val role: String?,
    // 묻지 않고 쓰게 할 도구. 여기에 없는 것은 거절한다. CLAUDE_CLI면 Claude Code의 표기다. 예: Edit, Bash(./gradlew *).
    val allowedTools: List<String>,
    // 실행에 쓸 자원을 고르는 방식.
    val selection: ResourceSelection,
    // 한 번 실행하는 시간의 상한. 넘기면 멈춘다.
    val timeLimit: Duration,
    // 한 번 실행하는 추정 비용의 상한. 구독이면 실제 청구액이 아니라 가격표로 계산한 값이다.
    val budgetUsd: BigDecimal,
) {
    init {
        require(NAME.matches(name)) { "에이전트의 이름이 올바르지 않습니다." }
        // 모델과 도구는 명령의 인자가 된다. "-"로 시작하는 값이 option으로 읽히지 않게 한다.
        require(MODEL.matches(model)) { "모델의 이름이 올바르지 않습니다." }
        require(role == null || (role.isNotBlank() && role.length <= MAX_ROLE_LENGTH)) { "역할이 비어 있거나 너무 깁니다." }
        require(allowedTools.size in 1..MAX_TOOLS && allowedTools.all { TOOL.matches(it) }) { "허용할 도구가 올바르지 않습니다." }
        require(timeLimit.isPositive && timeLimit <= MAX_TIME_LIMIT) { "시간 상한이 올바르지 않습니다." }
        require(budgetUsd.signum() > 0 && budgetUsd <= MAX_BUDGET && budgetUsd.stripTrailingZeros().scale() <= 2) { "금액 상한이 올바르지 않습니다." }
    }

    // 금액은 5와 5.00을 같게 본다.
    fun hasSameContent(other: AgentProfile): Boolean =
        budgetUsd.compareTo(other.budgetUsd) == 0 && this == other.copy(budgetUsd = budgetUsd)

    companion object {
        // 길이는 DB의 column에 맞춘다.
        private val NAME = Regex("[a-z0-9-]{1,50}")
        private val MODEL = Regex("[A-Za-z0-9][A-Za-z0-9._:/\\[\\]-]{0,99}")
        private val TOOL = Regex("[A-Za-z][A-Za-z0-9_-]{0,99}(\\([^\\p{Cntrl}]{1,200}\\))?")
        private const val MAX_ROLE_LENGTH = 4000
        private const val MAX_TOOLS = 100
        private val MAX_TIME_LIMIT: Duration = Duration.ofDays(1)
        private val MAX_BUDGET = BigDecimal(1000)
    }
}

// 에이전트를 실행하는 프로그램과, 그 프로그램에 쓸 수 있는 자원의 종류와 도구.
enum class AgentExecutor(
    val resourceTypes: Set<ResourceType>,
    // 허용할 수 있는 도구의 이름 전부. 서버가 정해 두지 않았으면 없다.
    val tools: List<String>?,
) {
    // Claude Code CLI(claude -p). 코드를 고치는 작업을 맡는다.
    CLAUDE_CLI(setOf(ResourceType.CLAUDE_SUBSCRIPTION, ResourceType.ANTHROPIC_API_KEY), tools = null),

    // 서버가 Spring AI로 모델을 부른다. 이슈를 읽기만 하는 분석을 맡는다(IssueAnalyzer).
    SPRING_AI(setOf(ResourceType.ANTHROPIC_API_KEY), AnalysisToolNames.ALL),
}

// 자원(AgentResource)을 고르는 방식과 후보의 이름.
data class ResourceSelection(
    val mode: SelectionMode,
    val resources: List<String>,
) {
    init {
        require(resources.distinct().size == resources.size) { "같은 자원을 두 번 적었습니다." }
        when (mode) {
            SelectionMode.FIXED -> require(resources.size == 1) { "고정이면 자원을 하나만 적습니다." }
            SelectionMode.ORDERED -> require(resources.isNotEmpty()) { "순서면 자원을 하나 이상 적습니다." }
            SelectionMode.AUTOMATIC -> require(resources.isEmpty()) { "맡김이면 자원을 적지 않습니다." }
        }
    }
}

enum class SelectionMode {
    // 적은 자원 하나만 쓴다.
    FIXED,
    // 적은 차례대로 본다.
    ORDERED,
    // 실행기에 맞는 자원 가운데 배분 규칙으로 고른다.
    AUTOMATIC,
}

// 등록한 에이전트의 한 버전. 고치면 새 버전이 되고 앞의 버전은 바뀌지 않는다.
class RegisteredAgent(
    // 1부터 센다.
    val version: Int,
    val profile: AgentProfile,
    val registeredAt: Instant,
)

// 에이전트를 적지 않은 작업을 맡을 에이전트. 설정 ade.default-agent에서 만든다(AdeConfiguration).
class DefaultAgent(
    val name: String?,
)
