package com.ade.api.ui

import com.ade.api.AgentRequest
import com.ade.api.InvalidAgentRequestException
import com.ade.domain.AgentExecutor
import com.ade.domain.AgentProfile
import com.ade.domain.AgentWork
import com.ade.domain.AnswerText
import com.ade.domain.RegisteredAgent
import com.ade.domain.ResourceState
import com.ade.domain.SelectionMode
import com.ade.domain.StarterAgents
import java.math.BigDecimal

// 화면에 적은 에이전트의 값. 거절됐을 때 그대로 다시 보여 주려고 적은 글을 그대로 둔다. 적지 않은 것은 빈 글이다.
class AgentForm(
    val name: String = "",
    val executor: String = "",
    val model: String = "",
    val role: String = "",
    // 한 줄에 하나.
    val allowedTools: String = "",
    val selection: String = "",
    // 고르는 차례대로 한 줄에 하나.
    val resources: String = "",
    val timeLimitMinutes: String = "",
    val budgetUsd: String = "",
    val fallback: String = "",
) {
    fun withName(name: String) = AgentForm(name, executor, model, role, allowedTools, selection, resources, timeLimitMinutes, budgetUsd, fallback)

    // 비운 것은 API에서 적지 않은 것과 같다. 기본값과 값의 규칙은 AgentRequest와 AgentProfile에 있다.
    // current는 고치는 에이전트의 지금 값이다. 역할을 고치지 않았으면 그대로 쓴다.
    fun toRequest(current: AgentProfile?): AgentRequest {
        // 모델을 채워 두므로 실행기만 바꾸고 보낼 수 있다. 다른 회사의 모델로 등록하면 맡은 작업이 모두 실패한다.
        if (executor == AgentExecutor.CODEX_CLI.name && model.trim().startsWith("claude")) throw InvalidAgentRequestException("Codex에 맞는 모델을 적습니다. 예: gpt-6.2-sol")
        return read(current)
    }

    private fun read(current: AgentProfile?) = AgentRequest(
        executor = written(executor)?.let { value -> AgentExecutor.entries.find { it.name == value } ?: throw InvalidAgentRequestException("실행기가 올바르지 않습니다.") },
        model = written(model),
        role = if (current != null && fromTextarea(role) == fromTextarea(current.role)) current.role else fromTextarea(role),
        allowedTools = lines(allowedTools),
        selection = written(selection)?.let { value -> SelectionMode.entries.find { it.name == value } ?: throw InvalidAgentRequestException("자원을 고르는 방식이 올바르지 않습니다.") },
        resources = lines(resources),
        // browser의 숫자 칸은 30.0이나 3e1도 보낸다.
        timeLimitMinutes = written(timeLimitMinutes)?.let { numberOf(it)?.let { minutes -> runCatching { minutes.longValueExact() }.getOrNull() } ?: throw InvalidAgentRequestException("Timeout은 분 단위의 정수로 적습니다.") },
        budgetUsd = written(budgetUsd)?.let { numberOf(it) ?: throw InvalidAgentRequestException("Budget은 숫자로 적습니다.") },
        fallback = written(fallback),
    )

    companion object {
        // 이름만 적으면 등록할 수 있게 채워 둔다.
        fun empty(): AgentForm = with(StarterAgents.forTask(StarterAgents.TASK_NAME).first()) { AgentForm(executor = executor.name, model = model, selection = selection.mode.name) }

        fun of(agent: AgentProfile) = with(agent) {
            AgentForm(
                name = name,
                executor = executor.name,
                model = model,
                role = role.orEmpty(),
                allowedTools = allowedTools.joinToString("\n"),
                selection = selection.mode.name,
                resources = selection.resources.joinToString("\n"),
                timeLimitMinutes = timeLimit.toMinutes().toString(),
                budgetUsd = budgetUsd.stripTrailingZeros().toPlainString(),
                fallback = fallback.orEmpty(),
            )
        }

        private fun written(value: String): String? = value.trim().ifEmpty { null }

        private fun numberOf(value: String): BigDecimal? = value.toBigDecimalOrNull()

        private fun lines(value: String): List<String>? = value.lines().map { it.trim() }.filter { it.isNotEmpty() }.ifEmpty { null }
    }
}

// 여러 줄을 적는 칸(textarea)의 글. 비웠으면 null이다. browser는 줄바꿈을 CRLF로 바꿔 보내고 맨 앞의 줄바꿈은 버린다.
// 채워 둔 글을 고쳤는지 볼 때는 원래 글에도 똑같이 한 뒤에 비교한다.
fun fromTextarea(value: String?): String? = value?.let { AnswerText.clean(it) }?.ifEmpty { null }

class AgentFormPage(
    val form: AgentForm,
    // 고치는 에이전트의 이름. 새로 등록하면 없다.
    val editing: String?,
    val action: String,
    val executors: List<Choice>,
    val selections: List<Choice>,
    val fallbacks: List<Choice>,
    // 등록한 자원. 예: claude-main (Claude 구독)
    val resources: List<String>,
    // 접어 둔 칸을 펴 둔다. 고칠 때와, 거절된 이유가 그 안에 있을 수 있을 때다.
    val detailed: Boolean,
) {
    companion object {
        fun of(form: AgentForm, editing: String?, agents: List<RegisteredAgent>, resources: List<ResourceState>, rejected: Boolean) = AgentFormPage(
            form = form,
            editing = editing,
            action = if (editing == null) "/ui/agents/new" else "/ui/agents/$editing/edit",
            // 등록한 뒤에는 실행기를 바꿀 수 없다.
            executors = AgentExecutor.entries.filter { editing == null || it.name == form.executor }.map { Choice(it.name, "${it.label}: ${it.description}", it.name == form.executor) },
            selections = SelectionMode.entries.map { Choice(it.name, it.label, it.name == form.selection) },
            fallbacks = (listOf("") + (agents.filter { it.profile.takes(AgentWork.TASK) && it.profile.name != editing }.map { it.profile.name } + form.fallback).filter { it.isNotEmpty() }.distinct())
                .map { Choice(it, it.ifEmpty { "None (자원이 빌 때까지 기다린다)" }, it == form.fallback) },
            resources = resources.map { "${it.resource.name} (${it.resource.type.label})" },
            detailed = editing != null || rejected,
        )
    }
}

class Choice(
    val value: String,
    val label: String,
    val selected: Boolean,
)
