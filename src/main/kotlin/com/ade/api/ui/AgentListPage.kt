package com.ade.api.ui

import com.ade.domain.AgentExecutor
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
    // 기본 에이전트를 설정하지 않았거나 아직 등록하지 않았으면 그렇게 알린다.
    val warning: String?,
    val resources: List<ResourceRow>,
) {
    companion object {
        fun of(agents: List<RegisteredAgent>, defaultName: String?, resources: List<ResourceState>, times: Times) = AgentListPage(
            agents = agents.map { AgentRow.of(it, defaultName, times) },
            warning = when {
                defaultName == null -> "기본 에이전트가 없어 이슈의 /ade 댓글을 맡을 수 없습니다. ade-local.yml의 ade.default-agent에 이름을 적고 서버를 다시 켭니다."
                agents.none { it.profile.name == defaultName } -> "기본 에이전트($defaultName)를 아직 등록하지 않아 이슈의 /ade 댓글을 맡을 수 없습니다."
                else -> null
            },
            resources = resources.map { ResourceRow.of(it, times) },
        )
    }
}

class AgentRow(
    val name: String,
    val isDefault: Boolean,
    val version: Int,
    val executor: String,
    val model: String,
    val role: String?,
    // 예: claude-main 또는 차례대로 claude-main, anthropic-key
    val resources: String,
    // 예: 한 번에 30분, $5.00까지
    val limits: String,
    val fallback: String?,
    val registered: Moment,
) {
    companion object {
        fun of(agent: RegisteredAgent, defaultName: String?, times: Times) = with(agent.profile) {
            AgentRow(
                name = name,
                isDefault = name == defaultName,
                version = agent.version,
                executor = executor.label,
                model = model,
                role = role,
                resources = when (selection.mode) {
                    SelectionMode.FIXED -> selection.resources.single()
                    SelectionMode.ORDERED -> "차례대로 ${selection.resources.joinToString()}"
                    SelectionMode.AUTOMATIC -> "서버가 고름"
                },
                limits = "한 번에 ${timeLimit.toMinutes()}분, ${usd(budgetUsd)}까지",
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
    // 예: 38일 뒤. 끝나는 날이 없으면 없다.
    val expires: Moment?,
    // 사용 한도에 걸려 쉬는 중이면 다시 쓸 때.
    val paused: Moment?,
    val meters: List<Meter>,
    // 구독인데 아직 한 번도 실행하지 않아 한도를 모른다.
    val unread: Boolean,
) {
    companion object {
        fun of(state: ResourceState, times: Times): ResourceRow = with(state.resource) {
            ResourceRow(
                name = name,
                type = type.label,
                running = state.usage.running,
                concurrency = concurrency,
                expires = expiresAt?.let { times.moment(it) },
                paused = state.lastLimit?.expectedReset?.takeIf { times.isAhead(it) }?.let { times.moment(it) },
                meters = listOfNotNull(budgetUsd?.let { Meter.budget(it, state) }) + state.quotas.map { Meter.quota(it, maxUtilization, times) },
                unread = budgetUsd == null && state.quotas.isEmpty(),
            )
        }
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
        fun budget(total: BigDecimal, state: ResourceState): Meter {
            val used: BigDecimal = state.usage.chargedUsd + state.usage.reservedUsd
            val left: BigDecimal = total - used
            return Meter(
                label = "예산 ${usd(total)}",
                percent = percentOf(used.divide(total, 4, RoundingMode.HALF_UP)),
                value = "${usd(state.usage.chargedUsd)} 씀",
                note = listOfNotNull(
                    state.usage.reservedUsd.takeIf { it.signum() > 0 }?.let { "실행 중인 일이 ${usd(it)}을 잡아 둠" },
                    if (left.signum() > 0) "${usd(left)} 남음" else "남은 예산 없음",
                ).joinToString(", "),
                full = left.signum() <= 0,
            )
        }

        fun quota(last: LastQuota, maxUtilization: Double, times: Times): Meter {
            val used: BigDecimal? = last.quota.lastUtilization
            val read = "${times.moment(last.readAt).adverb} 읽음"
            // 읽은 뒤에 초기화됐으면 그 값은 옛것이다.
            if (!times.isAhead(last.expectedReset)) return Meter(quotaName(last.quota.window), 0, "초기화됨", "$read. 다시 실행하면 새로 읽습니다", full = false)
            val full: Boolean = last.exceeds(maxUtilization)
            return Meter(
                label = quotaName(last.quota.window),
                percent = used?.let { percentOf(it) } ?: 0,
                value = used?.let { "${percent(it)} 씀" } ?: "읽지 못함",
                note = listOfNotNull(
                    "${percent(BigDecimal(maxUtilization))}를 넘어 쉬는 중".takeIf { full },
                    last.quota.resetsAt?.let { "${times.moment(it).text} 초기화" },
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
        AgentExecutor.SPRING_AI -> "이슈 분석"
    }

val AgentExecutor.description: String
    get() = when (this) {
        AgentExecutor.CLAUDE_CLI -> "코드를 고친다. Claude 구독이나 Anthropic API key"
        AgentExecutor.CODEX_CLI -> "코드를 고친다. OpenAI API key"
        AgentExecutor.SPRING_AI -> "이슈를 읽고 작업으로 나눈다. Anthropic API key"
    }

val SelectionMode.label: String
    get() = when (this) {
        SelectionMode.FIXED -> "아래에 적은 자원 하나만 쓴다"
        SelectionMode.ORDERED -> "아래에 적은 차례대로 보고, 지금 쓸 수 있는 첫 자원을 쓴다"
        SelectionMode.AUTOMATIC -> "서버가 고른다. 자원은 적지 않는다"
    }

val ResourceType.label: String
    get() = when (this) {
        ResourceType.CLAUDE_SUBSCRIPTION -> "Claude 구독"
        ResourceType.ANTHROPIC_API_KEY -> "Anthropic API key"
        ResourceType.OPENAI_API_KEY -> "OpenAI API key"
    }
