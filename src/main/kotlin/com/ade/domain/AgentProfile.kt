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
    // 묻지 않고 쓰게 할 도구. 여기에 없는 것은 거절한다. CLAUDE_CLI와 CODEX_CLI면 Claude Code의 표기다. 예: Edit, Bash(./gradlew *).
    val allowedTools: List<String>,
    // 실행에 쓸 자원을 고르는 방식.
    val selection: ResourceSelection,
    // 한 번 실행하는 시간의 상한. 넘기면 멈춘다.
    val timeLimit: Duration,
    // 한 번 실행하는 추정 비용의 상한. 구독이면 실제 청구액이 아니라 가격표로 계산한 값이다.
    val budgetUsd: BigDecimal,
    // 자원을 지금 하나도 쓸 수 없을 때 작업을 이어 맡을 에이전트의 이름. 없으면 기다린다.
    val fallback: String? = null,
) {
    init {
        require(NAME.matches(name)) { "에이전트의 이름이 올바르지 않습니다." }
        require(fallback == null || NAME.matches(fallback)) { "이어 맡을 에이전트의 이름이 올바르지 않습니다." }
        // 모델과 도구는 명령의 인자가 된다. "-"로 시작하는 값이 option으로 읽히지 않게 한다.
        require(MODEL.matches(model)) { "모델의 이름이 올바르지 않습니다." }
        require(role == null || (role.isNotBlank() && role.length <= MAX_ROLE_LENGTH)) { "역할이 비어 있거나 너무 깁니다." }
        require(allowedTools.size in 1..MAX_TOOLS && allowedTools.all { TOOL.matches(it) }) { "허용할 도구가 올바르지 않습니다." }
        require(timeLimit.isPositive && timeLimit <= MAX_TIME_LIMIT) { "제한 시간이 올바르지 않습니다." }
        require(budgetUsd.signum() > 0 && budgetUsd <= MAX_BUDGET && budgetUsd.stripTrailingZeros().scale() <= 2) { "비용 상한이 올바르지 않습니다." }
    }

    // 코드를 고칠 수 있는지. 아니면 읽기만 하는 일(병합 전 리뷰, Goal 나누기)만 맡는다.
    val canChangeCode: Boolean get() = executor.canChangeCode(allowedTools)

    // 그 일을 맡길 수 있는지. 작업은 코드를 고칠 수 있어야 한다.
    fun takes(work: AgentWork): Boolean = executor.work == work && (work != AgentWork.TASK || canChangeCode)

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
    val work: AgentWork,
    val resourceTypes: Set<ResourceType>,
    // 프로그램이 비용을 알려 주지 않아 서버가 모델의 가격으로 계산하는지.
    val pricedByServer: Boolean,
    // 허용할 수 있는 도구의 이름 전부. 서버가 정해 두지 않았으면 없다.
    val tools: List<String>? = null,
) {
    // Claude Code CLI(claude -p).
    CLAUDE_CLI(AgentWork.TASK, setOf(ResourceType.CLAUDE_SUBSCRIPTION, ResourceType.ANTHROPIC_API_KEY), pricedByServer = false),

    // Codex CLI(codex app-server).
    CODEX_CLI(AgentWork.TASK, setOf(ResourceType.OPENAI_API_KEY), pricedByServer = true),

    // 서버가 Spring AI로 모델을 부른다(IssueAnalyzer).
    SPRING_AI(AgentWork.ANALYSIS, setOf(ResourceType.ANTHROPIC_API_KEY), pricedByServer = true, AnalysisToolNames.ALL),
    ;

    // 허용할 도구를 적지 않았을 때의 값.
    val defaultTools: List<String> get() = tools ?: TASK_TOOLS

    fun supports(tool: String): Boolean = when (this) {
        CLAUDE_CLI -> true
        // container의 hook(docker/agent/codex/AllowTools.java)이 알아듣는 것. 명령은 빈칸 하나로 나눈 낱말이고, "*"는 끝에만 둔다.
        CODEX_CLI -> CODEX_TOOL.matches(tool)
        SPRING_AI -> tool in AnalysisToolNames.ALL
    }

    // 허용한 도구로 파일을 바꿀 수 있는지. 읽기만 한다고 아는 도구뿐일 때만 아니라고 한다. 모르는 도구까지 막으면 할 수 있는 일을 못 맡긴다.
    fun canChangeCode(tools: List<String>): Boolean = work == AgentWork.TASK && !tools.all { READ_ONLY_TOOL.matches(it) }

    companion object {
        // 도구를 정해 두지 않은 실행기(CLAUDE_CLI, CODEX_CLI)의 기본값.
        // rm과 mv가 없으면 파일을 지우거나 옮기는 이슈를 끝내지 못한다. ./gradlew로 무엇이든 실행할 수 있어, 빼도 더 안전해지지 않는다. 경계는 container다.
        // 에이전트는 저장소에 묶이지 않아 README의 "실행 환경"에서 확인한 언어의 것을 모두 둔다. 설치하지 않은 명령은 실행되지 않는다.
        // 읽기만 하는 git 명령도 적어야 한다. container의 .git이 작업 공간 밖을 가리켜 Claude Code가 스스로 허용하지 않는다.
        private val TASK_TOOLS: List<String> = listOf("Read", "Edit", "Write") +
            listOf("./gradlew", "git status", "git diff", "git log", "git show", "git ls-files", "git blame", "rm", "mv", "npm", "npx", "node", "pnpm", "yarn", "python", "python3", "pip", "pytest", "uv", "go", "mvn", "./mvnw").map { "Bash($it *)" }

        // 명령에 다른 명령이나 redirect를 이은 것은 넣지 않는다. find와 sed는 파일을 지우거나 고칠 수 있어 뺐다.
        private val READ_ONLY_TOOL = Regex("(Read|Glob|Grep|LS|WebFetch|WebSearch|TodoWrite)(\\((?s:.*)\\))?|Bash\\((git (diff|log|show|status|blame|grep|ls-files|rev-parse)|ls|cat|head|tail|grep|rg|wc|stat|file|tree|pwd)(\\*|[ :][^;&|<>`$()]*)?\\)")
        private val CODEX_TOOL = Regex("Read|Edit|Write|Bash|Bash\\([^\\s*?\"'`$|&;<>(){}\\[\\]\\\\#~]+( [^\\s*?\"'`$|&;<>(){}\\[\\]\\\\#~]+)*( \\*)?\\)")
    }
}

// 에이전트가 맡는 일.
enum class AgentWork {
    // 코드를 고쳐 PR을 여는 작업.
    TASK,
    // 이슈를 읽기만 하는 분석.
    ANALYSIS,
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
            SelectionMode.AUTOMATIC -> require(resources.isEmpty()) { "자동이면 자원을 적지 않습니다." }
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

// 에이전트를 적지 않은 일을 맡을 에이전트의 이름. 설정하지 않았으면 없고, 등록되어 있지 않을 수 있다. AdeConfiguration에서 만든다.
class DefaultAgents(
    // 작업. API로 에이전트를 적지 않고 맡겼거나 이슈의 댓글로 맡긴 것이다. 설정 ade.default-agent다.
    val task: String?,
    // 이슈의 댓글로 시작한 분석. 설정 ade.default-analyst다.
    val analysis: String?,
    // 저장소마다 작업을 맡을 이름. 저장소에 적은 것이 task보다 먼저다. 설정 ade.repositories의 default-agent다.
    val byRepository: Map<String, String> = emptyMap(),
    // 설정한 모든 저장소.
    private val repositories: List<String> = emptyList(),
) {
    // 저장소의 작업을 맡을 이름. 같은 것을 DB에서도 고른다(TurnSql.DefaultAgent).
    fun taskFor(repository: String): String? = byRepository[repository] ?: task

    // 이름마다 그것이 맡는 저장소. 맡을 에이전트가 없는 저장소는 null에 모은다. 저장소를 하나도 설정하지 않았으면 기본값만 있다.
    val repositoriesByTaskAgent: Map<String?, List<String>> =
        if (repositories.isEmpty()) mapOf(task to emptyList()) else repositories.groupBy { taskFor(it) }
}
