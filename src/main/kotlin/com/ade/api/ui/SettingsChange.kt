package com.ade.api.ui

import com.ade.domain.AgentRuntime
import com.ade.domain.Check
import com.ade.domain.ProjectRevision
import com.ade.domain.ProjectSettings

// 두 설정에서 달라진 것 하나.
class SettingsChange(
    // 화면의 칸 이름. 예: Base branch
    val label: String,
    // 지금 쓰는 값. 새로 생긴 것이면 없다.
    val before: String?,
    // 새로 저장한 값. 없어진 것이면 없다.
    val after: String?,
) {
    companion object {
        // 같은 것은 넣지 않는다. 에이전트를 적지 않은 것은 서버의 기본값이라고 적는다.
        fun between(active: ProjectRevision, latest: ProjectRevision, taskDefault: String?, analysisDefault: String?): List<SettingsChange> {
            fun change(label: String, value: (ProjectRevision) -> String): SettingsChange? = SettingsChange(label, value(active), value(latest)).takeIf { it.before != it.after }
            return listOfNotNull(
                change("Base branch") { it.settings.baseBranch },
                change("Task agent") { it.settings.agent ?: defaultLabel(taskDefault) },
                change("Analysis agent") { it.settings.analyst ?: defaultLabel(analysisDefault) },
                // 같은 이름이어도 서버의 설정에서 내용이 바뀌었을 수 있다. 이름과 내용을 따로 본다.
                change("Setup profile") { it.settings.setupProfile ?: "None" },
                change("Image") { it.runtime.image },
                change("Setup script") { it.runtime.setup ?: "None" },
                change("Allowed hosts") { hostsOf(it.runtime) },
            ) + checksBetween(active.settings, latest.settings)
        }

        // 명령이나 폴더가 같으면 같은 검증을 고친 것으로 본다.
        private fun checksBetween(active: ProjectSettings, latest: ProjectSettings): List<SettingsChange> {
            val before: MutableList<Check> = active.checks.toMutableList()
            val after: MutableList<Check> = latest.checks.toMutableList()
            fun pair(isSame: (Check, Check) -> Boolean): Map<Check, Check> = after.toList().mapNotNull { new -> before.find { isSame(it, new) }?.let { old -> before -= old; after -= new; new to old } }.toMap()
            pair { old, new -> textOf(old) == textOf(new) }
            val edited: Map<Check, Check> = pair { old, new -> old.command == new.command } + pair { old, new -> old.paths == new.paths }
            val changes: List<SettingsChange> = latest.checks.filter { it in edited || it in after }.map { SettingsChange("Check", edited[it]?.let { old -> textOf(old) }, textOf(it)) } +
                before.map { SettingsChange("Check", textOf(it), null) }
            if (changes.isNotEmpty() || active.checks.map { textOf(it) } == latest.checks.map { textOf(it) }) return changes
            // 적은 차례대로 실행한다.
            fun order(settings: ProjectSettings): String = settings.checks.mapIndexed { index, check -> "${index + 1}. ${check.command} (${placeOf(check)})" }.joinToString("\n")
            return listOf(SettingsChange("Check order", order(active), order(latest)))
        }

        private fun textOf(check: Check): String = listOfNotNull(
            check.command, PlannedCommand.of(check).let { "${it.place}, ${it.timeLimit}" }, check.dependsOn.takeIf { it.isNotEmpty() }?.let { "Depends on: ${it.joinToString()}" },
        ).joinToString("\n")
    }
}

// 고르지 않은 에이전트. 서버의 기본 에이전트가 맡는다.
fun defaultLabel(name: String?): String = "Server default (${name ?: "none"})"

// 모델 API 말고 연결할 수 있는 주소.
fun hostsOf(runtime: AgentRuntime): String = runtime.allowedHosts?.let { if (it.isEmpty()) "None" else it.sorted().joinToString() } ?: "서버의 기본 목록(docker/proxy/allowed-hosts.txt)"
