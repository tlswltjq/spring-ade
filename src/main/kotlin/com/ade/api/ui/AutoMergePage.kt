package com.ade.api.ui

import com.ade.domain.AutoMergePolicy
import com.ade.domain.AutoMergeRules
import com.ade.domain.GitHubSite
import com.ade.domain.MergeMethod
import com.ade.domain.ProjectSetup
import com.ade.domain.SettingsRejectedException

// 프로젝트의 자동 병합에 보여 줄 것.
class AutoMergePage(
    val head: ProjectHead,
    val enabled: Boolean,
    val status: String,
    // 지금 규칙의 요약.
    val limits: String,
    // 켤 수 없으면 그 이유.
    val obstacle: String?,
    val version: Int,
    val form: AutoMergeForm,
    // 저장하지 않은 값을 채워 둔 것이다.
    val unsaved: Boolean,
    val reviewers: List<Choice>,
    val methods: List<Choice>,
    // 설정으로 뺄 수 없는 것.
    val alwaysProtected: String,
) {
    companion object {
        // form이 없으면 저장한 규칙을 채운다.
        fun of(setup: ProjectSetup, author: String?, policy: AutoMergePolicy, form: AutoMergeForm?, site: GitHubSite): AutoMergePage {
            val shown: AutoMergeForm = form ?: AutoMergeForm.of(policy)
            val reviewers: List<String> = setup.taskAgents.filter { it != author }
            return AutoMergePage(
                head = ProjectHead.of(setup.project, ProjectSection.AUTO_MERGE, site),
                enabled = policy.enabled,
                status = if (policy.enabled) "켜져 있습니다. 규칙에 맞는 PR은 ${policy.reviewer} 에이전트가 리뷰한 뒤 스스로 병합합니다." else "꺼져 있습니다. 모든 PR을 사람이 병합합니다.",
                limits = "파일 ${policy.maxFiles}개나 ${policy.maxLines}줄을 넘거나, 정해 둔 위험한 파일을 바꾸면 사람에게 넘깁니다.",
                obstacle = if (author !in setup.taskAgents) "코드를 쓰는 에이전트를 먼저 등록해야 켤 수 있습니다." else null,
                version = policy.version,
                form = shown,
                unsaved = form != null,
                reviewers = listOf(Choice("", "저절로 정함", shown.reviewer.isEmpty())) + (reviewers + shown.reviewer).filter { it.isNotEmpty() }.distinct().map { Choice(it, it, it == shown.reviewer) },
                methods = MergeMethod.entries.map { Choice(it.name, labelOf(it), it.name == shown.method) },
                alwaysProtected = AutoMergeRules.ALWAYS_PROTECTED.joinToString(),
            )
        }

        private fun labelOf(method: MergeMethod): String = when (method) {
            MergeMethod.MERGE -> "병합 commit을 더한다 (merge)"
            MergeMethod.SQUASH -> "commit 하나로 만든다 (squash)"
        }
    }
}

// 화면에 적은 규칙. 거절됐을 때 그대로 다시 보여 주려고 적은 글을 그대로 둔다.
class AutoMergeForm(
    val enabled: Boolean,
    val reviewer: String,
    val method: String,
    val maxFiles: String,
    val maxLines: String,
    // 한 줄에 하나.
    val protectedPaths: String,
) {
    fun toPolicy(version: Int): AutoMergePolicy {
        fun reject(reason: String): Nothing = throw SettingsRejectedException(reason)
        return AutoMergePolicy(
            enabled, reviewer.ifEmpty { null },
            MergeMethod.entries.find { it.name == method } ?: reject("병합하는 방법을 고릅니다."),
            maxFiles.trim().toIntOrNull() ?: reject("바뀐 파일의 수를 숫자로 적습니다."),
            maxLines.trim().toIntOrNull() ?: reject("바뀐 줄의 수를 숫자로 적습니다."),
            protectedPaths.lines().map { it.trim() }.filter { it.isNotEmpty() },
            version,
        )
    }

    companion object {
        fun of(policy: AutoMergePolicy) = with(policy) { AutoMergeForm(enabled, reviewer.orEmpty(), method.name, "$maxFiles", "$maxLines", protectedPaths.joinToString("\n")) }
    }
}
