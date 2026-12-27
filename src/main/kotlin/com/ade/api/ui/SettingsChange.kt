package com.ade.api.ui

import com.ade.domain.AgentRuntime
import com.ade.domain.Check
import com.ade.domain.ProjectRevision
import com.ade.domain.ProjectSettings

// 두 설정에서 달라진 것 하나.
class SettingsChange(
    // 화면의 칸 이름. 예: 기준 브랜치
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
                change("기준 브랜치") { it.settings.baseBranch },
                change("작업 에이전트") { it.settings.agent ?: defaultLabel(taskDefault) },
                change("분석 에이전트") { it.settings.analyst ?: defaultLabel(analysisDefault) },
                // 같은 이름이어도 서버의 설정에서 내용이 바뀌었을 수 있다. 이름과 내용을 따로 본다.
                change("준비 방법") { it.settings.setupProfile ?: "없음" },
                change("이미지") { it.runtime.image },
                change("준비 스크립트") { it.runtime.setup ?: "없음" },
                change("허용한 주소") { hostsOf(it.runtime) },
            ) + checksBetween(active.settings, latest.settings)
        }

        // 명령이나 폴더가 같으면 같은 검증을 고친 것으로 본다.
        private fun checksBetween(active: ProjectSettings, latest: ProjectSettings): List<SettingsChange> {
            val before: MutableList<Check> = active.checks.toMutableList()
            val after: MutableList<Check> = latest.checks.toMutableList()
            fun pair(isSame: (Check, Check) -> Boolean): Map<Check, Check> = after.toList().mapNotNull { new -> before.find { isSame(it, new) }?.let { old -> before -= old; after -= new; new to old } }.toMap()
            val unchanged: Map<Check, Check> = pair { old, new -> old.command == new.command && old.paths == new.paths && old.dependsOn == new.dependsOn && old.timeLimit == new.timeLimit }
            val edited: Map<Check, Check> = pair { old, new -> old.command == new.command } + pair { old, new -> old.paths == new.paths }
            val changes: List<SettingsChange> = latest.checks.filter { it in edited || it in after }.map { SettingsChange("검증", edited[it]?.let { old -> textOf(old) }, textOf(it)) } +
                before.map { SettingsChange("검증", textOf(it), null) }
            // 적은 차례대로 실행한다. 둘 다에 있는 것의 차례가 바뀌었는지 본다.
            val kept: List<Check> = latest.checks.filter { it !in after }.map { edited[it] ?: unchanged.getValue(it) }
            if (kept == active.checks.filter { it in kept }) return changes
            fun order(settings: ProjectSettings): String = settings.checks.mapIndexed { index, check -> "${index + 1}. ${check.command} (${placeOf(check)})" }.joinToString("\n")
            return changes + SettingsChange("검증 차례", order(active), order(latest))
        }

        private fun textOf(check: Check): String = listOfNotNull(
            check.command, PlannedCommand.of(check).let { "${it.place}, ${it.timeLimit}" }, check.dependsOn.takeIf { it.isNotEmpty() }?.let { "함께 보는 폴더: ${it.joinToString()}" },
        ).joinToString("\n")
    }
}

// 고르지 않은 에이전트. 서버의 기본 에이전트가 맡는다.
fun defaultLabel(name: String?): String = "서버 기본값 (${name ?: "없음"})"

// 모델 API 말고 연결할 수 있는 주소.
fun hostsOf(runtime: AgentRuntime): String = runtime.allowedHosts?.let { if (it.isEmpty()) "없음" else it.sorted().joinToString() } ?: "서버의 기본 목록(docker/proxy/allowed-hosts.txt)"
