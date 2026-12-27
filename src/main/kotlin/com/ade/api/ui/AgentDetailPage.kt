package com.ade.api.ui

import com.ade.domain.AgentExecutor
import com.ade.domain.AgentProfile
import com.ade.domain.AgentReach
import com.ade.domain.AgentWork
import com.ade.domain.DefaultAgents
import com.ade.domain.RegisteredAgent
import com.ade.domain.RepositoryDuties
import com.ade.domain.RepositoryDuty
import com.ade.domain.SelectionMode

// 에이전트 하나의 화면에 보여 줄 것. 읽기만 한다.
class AgentDetailPage(
    val name: String,
    val duty: String?,
    val editHref: String,
    val reach: AgentReachInfo,
    val executor: String,
    val model: String,
    val resources: String,
    val fallback: AgentLink?,
    val limits: String,
    val role: String?,
    val tools: List<String>,
    // 실행기의 기본값과 같은지.
    val defaultTools: Boolean,
    // 도구가 읽기만 해서 작업을 맡지 못하는지. 분석은 본래 읽기만 하므로 알리지 않는다.
    val readOnly: Boolean,
    // 새 것부터다.
    val versions: List<AgentVersion>,
    // 다 보여 주지 않은 앞의 버전의 수.
    val olderVersions: Int,
) {
    companion object {
        private const val MAX_VERSIONS = 20

        // versions는 새 것부터고 하나 이상 있다.
        fun of(versions: List<RegisteredAgent>, reach: AgentReach, defaults: DefaultAgents, times: Times): AgentDetailPage {
            val agent: AgentProfile = versions.first().profile
            return AgentDetailPage(
                name = agent.name,
                duty = AgentRow.dutyOf(agent.name, defaults),
                editHref = AgentLink.editOf(agent.name),
                reach = AgentReachInfo.of(reach),
                executor = agent.executor.label,
                model = agent.model,
                resources = agent.resourceText,
                fallback = agent.fallback?.let { AgentLink(it) },
                limits = agent.limitText,
                role = agent.role,
                tools = agent.allowedTools,
                defaultTools = agent.allowedTools.toSet() == agent.executor.defaultTools.toSet(),
                readOnly = agent.executor.work == AgentWork.TASK && !agent.canChangeCode,
                versions = versions.take(MAX_VERSIONS).mapIndexed { index, version -> AgentVersion.of(version, versions.getOrNull(index + 1), times) },
                olderVersions = maxOf(versions.size - MAX_VERSIONS, 0),
            )
        }
    }
}

// 에이전트의 이름과 그 화면의 주소.
class AgentLink(val name: String) {
    // API로는 new라는 이름도 등록할 수 있다. 그 주소는 등록하는 화면이라 고치는 화면으로 보낸다.
    val href: String = if (name == "new") editOf(name) else "/ui/agents/$name"

    companion object {
        fun editOf(name: String): String = "/ui/agents/$name/edit"
    }
}

// 어디에서 쓰는지.
class AgentReachInfo(
    val repositories: List<RepositoryUse>,
    val fallbackOf: List<AgentLink>,
    val plansGoals: Boolean,
    // 고치면 새 버전으로 시작할 것. 예: 작업 2개, 분석 1개. 없으면 null이다.
    val queued: String?,
    val used: Boolean,
) {
    // 목록에 한 줄로 적을 것. 예: octo/shop, octo/web 외 2개. 쓰는 저장소가 없으면 null이다.
    val summary: String?
        get() = repositories.takeIf { it.isNotEmpty() }?.let { all -> all.take(MAX_NAMES).joinToString { it.name } + if (all.size > MAX_NAMES) " 외 ${all.size - MAX_NAMES}개" else "" }

    companion object {
        private const val MAX_NAMES = 3

        fun of(reach: AgentReach) = AgentReachInfo(
            repositories = reach.repositories.map { RepositoryUse.of(it) },
            fallbackOf = reach.fallbackOf.map { AgentLink(it) },
            plansGoals = reach.plansGoals,
            queued = listOfNotNull(
                reach.queuedTasks.takeIf { it > 0 }?.let { "작업 ${it}개" },
                reach.queuedAnalyses.takeIf { it > 0 }?.let { "분석 ${it}개" },
            ).joinToString().ifEmpty { null },
            used = reach.isUsed,
        )
    }
}

class RepositoryUse(
    val name: String,
    // 프로젝트의 화면. 프로젝트가 없는 서버면 그 저장소의 작업이다.
    val href: String,
    // 예: 작업, 분석
    val duties: String,
) {
    companion object {
        fun of(use: RepositoryDuties) = RepositoryUse(
            name = use.repository.name,
            href = use.repository.projectId?.let { "/ui/projects/${it.value}" } ?: "/ui/tasks?repo=${use.repository.name}",
            duties = use.duties.joinToString { it.label },
        )
    }
}

val RepositoryDuty.label: String
    get() = when (this) {
        RepositoryDuty.TASK -> "작업"
        RepositoryDuty.ANALYSIS -> "분석"
        RepositoryDuty.MERGE_REVIEW -> "병합 전 검토"
    }

// 한 버전과, 바로 앞의 버전에서 바뀐 것.
class AgentVersion(
    val number: Int,
    val registered: Moment,
    val first: Boolean,
    // 처음 등록한 것이면 비어 있다.
    val changes: List<AgentChange>,
) {
    companion object {
        fun of(agent: RegisteredAgent, before: RegisteredAgent?, times: Times) =
            AgentVersion(agent.version, times.moment(agent.registeredAt), first = before == null, before?.let { AgentChange.between(it.profile, agent.profile) }.orEmpty())
    }
}

class AgentChange(
    val label: String,
    // 줄이 길 수 있어 따로 보여 준다. 도구면 빠진 것과 더한 것이다.
    val before: String?,
    val after: String?,
) {
    companion object {
        private const val NONE = "없음"

        // 이름과 실행기는 바꿀 수 없다.
        fun between(old: AgentProfile, new: AgentProfile): List<AgentChange> = listOfNotNull(
            change("모델", old.model, new.model),
            change("역할", old.role, new.role),
            change("자원", old.resourceText, new.resourceText),
            change("대체 에이전트", old.fallback, new.fallback),
            change("상한", old.limitText, new.limitText),
        ) + ToolChange.between(old.allowedTools, new.allowedTools).let { tools ->
            when {
                tools != null -> listOf(AgentChange("도구", tools.removed.ifEmpty { null }, tools.added.ifEmpty { null }))
                old.allowedTools != new.allowedTools -> listOf(AgentChange("도구", before = null, after = "같은 도구의 차례나 중복만 바뀜"))
                else -> emptyList()
            }
        }

        private fun change(label: String, before: String?, after: String?): AgentChange? = if (before == after) null else AgentChange(label, before ?: NONE, after ?: NONE)
    }
}

// 도구의 목록이 달라진 것. 예: Edit, Write
class ToolChange(
    val added: String,
    val removed: String,
) {
    companion object {
        // 차례만 다르면 같은 것이고 null이다.
        fun between(old: List<String>, new: List<String>): ToolChange? =
            if (old.toSet() == new.toSet()) null else ToolChange(added = (new - old.toSet()).distinct().joinToString(), removed = (old - new.toSet()).distinct().joinToString())
    }
}

// 예: claude-main 또는 claude-main → anthropic-key
val AgentProfile.resourceText: String
    get() = when (selection.mode) {
        SelectionMode.FIXED -> selection.resources.single()
        // 하나뿐이면 FIXED와 똑같이 보인다.
        SelectionMode.ORDERED -> selection.resources.singleOrNull()?.let { "$it (차례대로)" } ?: selection.resources.joinToString(" → ")
        SelectionMode.AUTOMATIC -> "자동"
    }

// 예: 실행마다 30분, $5.00
val AgentProfile.limitText: String get() = "실행마다 ${timeLimit.toMinutes()}분, ${usd(budgetUsd)}"

// 실행기 하나의 기본 도구.
class DefaultTools(
    val executor: String,
    val tools: List<String>,
) {
    companion object {
        fun of(executor: AgentExecutor) = DefaultTools(executor.label, executor.defaultTools)
    }
}
