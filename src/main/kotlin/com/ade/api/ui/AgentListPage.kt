package com.ade.api.ui

import com.ade.domain.AgentExecutor
import com.ade.domain.AgentProfile
import com.ade.domain.AgentResource
import com.ade.domain.AgentWork
import com.ade.domain.DefaultAgents
import com.ade.domain.LastQuota
import com.ade.domain.RegisteredAgent
import com.ade.domain.ResourceState
import com.ade.domain.ResourceType
import com.ade.domain.SelectionMode
import java.math.BigDecimal
import java.math.RoundingMode

// 에이전트와 자원의 화면에 보여 줄 것. 자원의 인증 정보는 여기까지 오지 않는다(ResourceCredentials).
class AgentListPage(
    val agents: List<AgentRow>,
    // 이슈의 댓글로 시킨 일을 맡을 수 없으면 그 이유.
    val warnings: List<String>,
    val resources: List<ResourceRow>,
) {
    companion object {
        fun of(agents: List<RegisteredAgent>, defaults: DefaultAgents, resources: List<ResourceState>, times: Times) = AgentListPage(
            agents = agents.map { AgentRow.of(it, defaults, times) },
            warnings = defaults.repositoriesByTaskAgent.mapNotNull { (name, repositories) -> taskWarning(agents, name, whose(repositories, defaults)) } + listOfNotNull(analysisWarning(agents, defaults.analysis)),
            resources = resources.map { ResourceRow.of(it, agents.map { agent -> agent.profile }, times) },
        )

        private fun taskWarning(agents: List<RegisteredAgent>, name: String?, whose: String): String? {
            if (name == null) return "${whose}기본 에이전트가 없어 이슈의 /ade 댓글을 맡을 수 없습니다. ade-local.yml의 ade.default-agent에 이름을 적고 서버를 다시 켭니다."
            val agent: AgentProfile = agents.find { it.profile.name == name }?.profile ?: return "${whose}기본 에이전트($name)를 아직 등록하지 않아 이슈의 /ade 댓글을 맡을 수 없습니다."
            return when {
                agent.takes(AgentWork.TASK) -> null
                agent.executor.work == AgentWork.TASK -> "${whose}기본 에이전트($name)에 코드를 고칠 도구가 없어 이슈의 /ade 댓글을 맡을 수 없습니다."
                else -> "${whose}기본 에이전트($name)가 이슈 분석을 맡는 것이라 이슈의 /ade 댓글을 맡을 수 없습니다."
            }
        }

        // 저장소마다 다르면 어느 저장소의 것인지 적는다. 예: "octo/web의 "
        private fun whose(repositories: List<String>, defaults: DefaultAgents): String =
            if (defaults.repositoriesByTaskAgent.size == 1) "" else "${repositories.joinToString()}의 "

        private fun analysisWarning(agents: List<RegisteredAgent>, name: String?): String? {
            // 분석하는 에이전트가 하나도 없으면 분석을 쓰지 않는 것이다.
            if (name == null) return if (agents.none { it.profile.executor.work == AgentWork.ANALYSIS }) null
            else "이슈의 /ade 분석 댓글을 맡을 에이전트가 정해져 있지 않습니다. ade-local.yml의 ade.default-analyst에 이름을 적고 서버를 다시 켭니다."
            val agent: AgentProfile = agents.find { it.profile.name == name }?.profile ?: return "분석을 맡을 에이전트($name)를 아직 등록하지 않아 이슈의 /ade 분석 댓글을 맡을 수 없습니다."
            return if (agent.executor.work == AgentWork.ANALYSIS) null else "분석을 맡을 에이전트($name)가 작업을 맡는 것이라 이슈의 /ade 분석 댓글을 맡을 수 없습니다."
        }
    }
}

class AgentRow(
    val name: String,
    // 이슈의 댓글로 시킨 일을 맡는 것이면 그 이름. 예: Task default
    val duty: String?,
    val version: Int,
    val executor: String,
    val model: String,
    val role: String?,
    // 예: claude-main 또는 claude-main → anthropic-key
    val resources: String,
    // 예: 30 min, $5.00 per run
    val limits: String,
    val fallback: String?,
    val registered: Moment,
) {
    companion object {
        fun of(agent: RegisteredAgent, defaults: DefaultAgents, times: Times) = with(agent.profile) {
            AgentRow(
                name = name,
                duty = defaults.repositoriesByTaskAgent[name]?.let { repositories -> if (defaults.repositoriesByTaskAgent.size == 1) "Task default" else "Task default: ${repositories.joinToString()}" }
                    ?: if (name == defaults.analysis) "Analysis default" else null,
                version = agent.version,
                executor = executor.label,
                model = model,
                role = role,
                resources = when (selection.mode) {
                    SelectionMode.FIXED -> selection.resources.single()
                    SelectionMode.ORDERED -> selection.resources.joinToString(" → ")
                    SelectionMode.AUTOMATIC -> "Automatic"
                },
                limits = "${timeLimit.toMinutes()} min, ${usd(budgetUsd)} per run",
                fallback = fallback,
                registered = times.moment(agent.registeredAt),
            )
        }
    }
}

class ResourceRow(
    val name: String,
    val type: String,
    val running: Int,
    val concurrency: Int,
    // 쓸 수 있는 마지막 날. 끝나는 날이 없으면 없다.
    val lastDay: String?,
    // 지금 새로 시작하지 않는 이유. 시작할 수 있으면 없다.
    val stopped: String?,
    val meters: List<Meter>,
    // 구독인데 아직 한 번도 실행하지 않아 한도를 모른다.
    val unread: Boolean,
) {
    companion object {
        fun of(state: ResourceState, agents: List<AgentProfile>, times: Times): ResourceRow = with(state.resource) {
            ResourceRow(
                name = name,
                type = type.label,
                running = state.usage.running,
                concurrency = concurrency,
                // expiresAt은 마지막 날의 다음 날 0시다.
                lastDay = expiresAt?.let { times.date(it.minusSeconds(1)) },
                stopped = when {
                    expiresAt != null && !times.isAhead(expiresAt) -> "쓰는 기간이 끝나 쓰지 않습니다."
                    else -> state.findPause(times.now)?.let { "${it.reason.description}. ${times.moment(checkNotNull(it.until)).adverb} 다시 봅니다." }
                },
                meters = listOfNotNull(budgetUsd?.let { Meter.budget(it, state, agents.filter { agent -> canChoose(agent) && !state.affords(agent) }) }) + state.quotas.map { Meter.quota(it, maxUtilization, times) },
                unread = budgetUsd == null && state.quotas.isEmpty(),
            )
        }

        private fun AgentResource.canChoose(agent: AgentProfile): Boolean =
            type in agent.executor.resourceTypes && (agent.selection.mode == SelectionMode.AUTOMATIC || name in agent.selection.resources)
    }
}

// 얼마나 찼는지 막대로 보여 준다. 숫자는 늘 글로 함께 둔다.
class Meter(
    val label: String,
    // 0부터 100까지. 넘어도 100으로 그린다. 모르면 0이다.
    val percent: Int,
    val value: String,
    val note: String,
    // 새로 시작하지 않을 만큼 찼다.
    val full: Boolean,
) {
    companion object {
        // blocked는 남은 예산으로 시작할 수 없는 에이전트다.
        fun budget(total: BigDecimal, state: ResourceState, blocked: List<AgentProfile>): Meter {
            val used: BigDecimal = state.usage.chargedUsd + state.usage.reservedUsd
            val left: BigDecimal = total - used
            return Meter(
                label = "Budget ${usd(total)}",
                percent = percentOf(used.divide(total, 4, RoundingMode.HALF_UP)),
                value = "${usd(state.usage.chargedUsd)} used",
                note = listOfNotNull(
                    state.usage.reservedUsd.takeIf { it.signum() > 0 }?.let { "실행 중인 일이 ${usd(it)}을 잡아 둠" },
                    if (left.signum() > 0) "${usd(left)} 남음" else "남은 예산 없음",
                    blocked.takeIf { it.isNotEmpty() }?.let { "한 번에 금액 상한의 1.2배를 잡으므로 지금 시작하지 못하는 에이전트: ${it.joinToString { agent -> agent.name }}" },
                ).joinToString(". "),
                full = left.signum() <= 0 || blocked.isNotEmpty(),
            )
        }

        fun quota(last: LastQuota, maxUtilization: Double, times: Times): Meter {
            val used: BigDecimal? = last.quota.lastUtilization
            val read = "${times.moment(last.readAt).adverb} 읽음"
            // 읽은 뒤에 초기화됐으면 그 값은 옛것이다.
            if (last.quota.resetsAt?.let { times.isAhead(it) } == false) return Meter(quotaName(last.quota.window), 0, "Reset", "$read. 다시 실행하면 새로 읽습니다", full = false)
            // 언제 초기화되는지 모르면 한 시간 뒤에는 다시 써 본다(LastQuota).
            val full: Boolean = last.exceeds(maxUtilization) && times.isAhead(last.expectedReset)
            return Meter(
                label = quotaName(last.quota.window),
                percent = used?.let { percentOf(it) } ?: 0,
                value = used?.let { "${percent(it)} used" } ?: "Unknown",
                note = listOfNotNull(
                    "${percent(BigDecimal(maxUtilization))}를 넘어 초기화를 기다림".takeIf { full },
                    last.quota.resetsAt?.let { "${times.moment(it).text} 초기화" } ?: "초기화되는 때를 모름",
                    read,
                ).joinToString(", "),
                full = full,
            )
        }

        private fun percentOf(ratio: BigDecimal): Int = ratio.movePointRight(2).setScale(0, RoundingMode.HALF_UP).toInt().coerceIn(0, 100)
    }
}

val AgentExecutor.label: String
    get() = when (this) {
        AgentExecutor.CLAUDE_CLI -> "Claude Code"
        AgentExecutor.CODEX_CLI -> "Codex"
        AgentExecutor.SPRING_AI -> "Issue analysis"
    }

val AgentExecutor.description: String
    get() = when (this) {
        AgentExecutor.CLAUDE_CLI -> "코드를 고친다. Claude 구독이나 Anthropic API key"
        AgentExecutor.CODEX_CLI -> "코드를 고친다. OpenAI API key"
        AgentExecutor.SPRING_AI -> "이슈를 읽고 작업으로 나눈다. Anthropic API key"
    }

val SelectionMode.label: String
    get() = when (this) {
        SelectionMode.FIXED -> "Fixed: 적은 자원 하나만 쓴다"
        SelectionMode.ORDERED -> "Ordered: 적은 차례대로 보고, 지금 쓸 수 있는 첫 자원을 쓴다"
        SelectionMode.AUTOMATIC -> "Automatic: 서버가 고른다. 자원은 적지 않는다"
    }

val ResourceType.label: String
    get() = when (this) {
        ResourceType.CLAUDE_SUBSCRIPTION -> "Claude subscription"
        ResourceType.ANTHROPIC_API_KEY -> "Anthropic API key"
        ResourceType.OPENAI_API_KEY -> "OpenAI API key"
    }
