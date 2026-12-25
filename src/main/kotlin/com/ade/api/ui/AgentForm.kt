package com.ade.api.ui

import com.ade.api.AgentRequest
import com.ade.api.InvalidAgentRequestException
import com.ade.domain.AgentExecutor
import com.ade.domain.AgentProfile
import com.ade.domain.RegisteredAgent
import com.ade.domain.ResourceState
import com.ade.domain.SelectionMode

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
    fun toRequest(): AgentRequest = try {
        AgentRequest(
            executor = written(executor)?.let { AgentExecutor.valueOf(it) },
            model = written(model),
            // browser는 줄바꿈을 CRLF로 보낸다.
            role = written(role)?.replace("\r\n", "\n"),
            allowedTools = lines(allowedTools),
            selection = written(selection)?.let { SelectionMode.valueOf(it) },
            resources = lines(resources),
            timeLimitMinutes = written(timeLimitMinutes)?.toLong(),
            budgetUsd = written(budgetUsd)?.toBigDecimal(),
            fallback = written(fallback),
        )
    } catch (e: IllegalArgumentException) {
        // 숫자가 아니거나 없는 선택지다. NumberFormatException도 여기에 든다.
        throw InvalidAgentRequestException()
    }

    companion object {
        fun empty() = AgentForm(executor = AgentExecutor.CLAUDE_CLI.name, selection = SelectionMode.FIXED.name)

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

        private fun lines(value: String): List<String>? = value.lines().map { it.trim() }.filter { it.isNotEmpty() }.ifEmpty { null }
    }
}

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
) {
    companion object {
        fun of(form: AgentForm, editing: String?, agents: List<RegisteredAgent>, resources: List<ResourceState>) = AgentFormPage(
            form = form,
            editing = editing,
            action = if (editing == null) "/ui/agents/new" else "/ui/agents/$editing/edit",
            // 등록한 뒤에는 실행기를 바꿀 수 없다.
            executors = AgentExecutor.entries.filter { editing == null || it.name == form.executor }.map { Choice(it.name, "${it.label}: ${it.description}", it.name == form.executor) },
            selections = SelectionMode.entries.map { Choice(it.name, it.label, it.name == form.selection) },
            fallbacks = (listOf("") + (agents.filter { it.profile.executor != AgentExecutor.SPRING_AI && it.profile.name != editing }.map { it.profile.name } + form.fallback).filter { it.isNotEmpty() }.distinct())
                .map { Choice(it, it.ifEmpty { "없음. 자원이 빌 때까지 기다린다" }, it == form.fallback) },
            resources = resources.map { "${it.resource.name} (${it.resource.type.label})" },
        )
    }
}

class Choice(
    val value: String,
    val label: String,
    val selected: Boolean,
)
