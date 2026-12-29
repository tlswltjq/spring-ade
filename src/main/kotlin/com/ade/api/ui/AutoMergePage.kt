package com.ade.api.ui

import com.ade.domain.AfterMerge
import com.ade.domain.AutoMergeCounts
import com.ade.domain.AutoMergeForecast
import com.ade.domain.AutoMergePolicy
import com.ade.domain.AutoMergeRecord
import com.ade.domain.AutoMergeResults
import com.ade.domain.AutoMergeRules
import com.ade.domain.AutoMergeStatus
import com.ade.domain.GitHubSite
import com.ade.domain.MergeMethod
import com.ade.domain.MergeOutlook
import com.ade.domain.MergeScope
import com.ade.domain.OutsideReview
import com.ade.domain.ProjectSetup
import com.ade.domain.SettingsRejectedException
import com.ade.domain.Task
import com.ade.domain.TaskKind

// 프로젝트의 자동 병합에 보여 줄 것.
class AutoMergePage(
    val head: ProjectHead,
    val enabled: Boolean,
    val badge: Badge,
    val status: String,
    // 지금 규칙의 요약.
    val limits: String,
    // 서버가 멈춘 이유.
    val halted: String?,
    // 켜 둔 동안 살펴본 PR을 얼마나 스스로 병합했는지. 아직 병합된 것이 없으면 없다.
    val counts: String?,
    // ADE의 작업이 열지 않은 PR을 어디까지 맡는지.
    val outsideStatus: String,
    val outsideChoices: List<Choice>,
    // 정해 둔 최종 결정권자. 정하지 않았으면 비어 있고, 그때 부르는 사람이 defaultDecisionMaker다.
    val decisionMaker: String,
    val defaultDecisionMaker: String,
    // 켜면 규칙을 따를 열린 PR. 없거나 이미 따르고 있으면 없다.
    val preview: AutoMergePreview?,
    val held: List<AutoMergeRow>,
    val merged: List<AutoMergeRow>,
    // 켤 수 없으면 그 이유.
    val obstacle: String?,
    val version: Int,
    val form: AutoMergeForm,
    // 저장하지 않은 값을 채워 둔 것이다.
    val unsaved: Boolean,
    // 어떤 PR을 병합할지.
    val targets: List<Choice>,
    // 어디까지 승인 없이 병합할지.
    val scopes: List<Choice>,
    val reviewers: List<Choice>,
    val methods: List<Choice>,
    // 설정으로 뺄 수 없는 것.
    val alwaysProtected: String,
    // ADE가 스스로 병합하는데, 기본값에는 있고 이 규칙에는 없는 보호 경로. 없으면 null이다.
    val missingPaths: String?,
) {
    companion object {
        // form이 없으면 저장한 규칙을 채운다.
        fun of(setup: ProjectSetup, author: String?, policy: AutoMergePolicy, defaultDecisionMaker: String, form: AutoMergeForm?, results: AutoMergeResults, forecasts: List<AutoMergeForecast>, site: GitHubSite, times: Times): AutoMergePage {
            val shown: AutoMergeForm = form ?: AutoMergeForm.of(policy)
            val reviewers: List<String> = setup.reviewAgents.filter { it != author }
            return AutoMergePage(
                head = ProjectHead.of(setup.project, ProjectSection.AUTO_MERGE, site),
                enabled = policy.enabled,
                badge = if (policy.haltedReason != null) Badge("멈춤", "critical") else if (policy.enabled) Badge("켜짐", "good") else Badge("꺼짐", "plain"),
                status = when {
                    !policy.enabled -> "꺼져 있습니다. ${if (policy.outside == OutsideReview.MERGE) "ADE가 생성한 PR은 직접 병합합니다. 외부 PR은 아래에서 따로 설정합니다." else "모든 PR을 직접 병합합니다."}${if (policy.goalOnly) " 켜면 목표로 생성한 PR에만 적용합니다." else ""}"
                    policy.goalOnly -> "켜져 있습니다. 목표로 생성한 PR은 ${policy.reviewer} 에이전트가 리뷰합니다. ${describe(policy.scope)} ${if (policy.outside == OutsideReview.MERGE) "ADE가 생성한 다른 PR은 직접 병합합니다. 외부 PR은 아래에서 따로 설정합니다." else "다른 PR은 직접 병합합니다."}"
                    else -> "켜져 있습니다. ADE가 생성한 PR은 ${policy.reviewer} 에이전트가 리뷰합니다. ${describe(policy.scope)}"
                },
                limits = "파일 ${policy.maxFiles}개나 ${policy.maxLines}줄을 넘으면 심층 리뷰를 추가로 진행합니다. 보호 경로의 파일을 변경하면 직접 확인을 요청합니다.",
                halted = policy.haltedReason,
                counts = describe(results.counts),
                outsideStatus = when (policy.outside) {
                    OutsideReview.OFF -> "맡지 않습니다. 사람이나 다른 AI가 생성한 PR은 확인하지 않습니다."
                    OutsideReview.REVIEW -> "사람이나 다른 AI가 생성한 PR을 ${policy.reviewer} 에이전트가 리뷰하고, 판정 결과와 이유를 PR에 댓글로 남깁니다. 병합은 직접 진행해야 합니다."
                    OutsideReview.MERGE -> "사람이나 다른 AI가 생성한 PR을 ${policy.reviewer} 에이전트가 리뷰하고, 판정 결과와 이유를 PR에 댓글로 남깁니다. ${if (policy.scope == MergeScope.DOCUMENTS) "문서만 변경한 T1 PR은 ADE가 병합하고, 그 밖의 PR과" else "규칙을 충족한 T1, T2 PR은 ADE가 병합하고,"} 결정이 필요한 사항은 최종 결정권자(${policy.decisionMaker ?: defaultDecisionMaker})에게 PR에서 확인을 요청합니다."
                },
                outsideChoices = OutsideReview.entries.map { Choice(it.name, labelOf(it), it == policy.outside) },
                decisionMaker = policy.decisionMaker.orEmpty(),
                defaultDecisionMaker = defaultDecisionMaker,
                // 켤 수 없으면 켠 뒤의 일을 말하지 않는다.
                preview = if (forecasts.isEmpty() || author !in setup.taskAgents) null else AutoMergePreview.of(forecasts, policy, site),
                // 위의 표에 본 결과가 있으면, 켜 두었을 때 적은 옛 이유를 또 보이지 않는다. 리뷰한 글은 여기에만 있어 남긴다.
                held = results.held.filter { record -> author !in setup.taskAgents || record.report != null || forecasts.none { it.task.id == record.task.id && it.outlook != MergeOutlook.UNKNOWN } }.map { AutoMergeRow.of(it, site, times) },
                merged = results.merged.map { AutoMergeRow.of(it, site, times) },
                obstacle = if (author !in setup.taskAgents) "코드를 고칠 수 있는 에이전트를 프로젝트의 작업 에이전트로 정해야 켤 수 있습니다." else null,
                version = policy.version,
                form = shown,
                unsaved = form != null,
                targets = listOf(true to "목표로 생성한 PR만", false to "모든 PR").map { (goalOnly, label) -> Choice("$goalOnly", label, goalOnly == (shown.goalOnly ?: policy.goalOnly)) },
                scopes = MergeScope.entries.map { Choice(it.name, labelOf(it), it.name == (shown.scope ?: policy.scope.name)) },
                reviewers = listOf(Choice("", "자동", shown.reviewer.isEmpty())) + (reviewers + shown.reviewer).filter { it.isNotEmpty() }.distinct().map { Choice(it, it, it == shown.reviewer) },
                methods = MergeMethod.entries.map { Choice(it.name, labelOf(it), it.name == shown.method) },
                alwaysProtected = AutoMergeRules.ALWAYS_PROTECTED.joinToString(),
                missingPaths = policy.missingPaths.takeIf { it.isNotEmpty() && (policy.enabled || policy.outside == OutsideReview.MERGE) }?.joinToString(),
            )
        }

        private fun describe(scope: MergeScope): String = when (scope) {
            MergeScope.DOCUMENTS -> "문서만 변경한 T1 PR은 자동 병합하고, 나머지는 리뷰 결과와 함께 확인을 요청합니다."
            MergeScope.SMALL_CHANGES -> "규칙을 충족한 T1, T2 PR은 자동 병합하고, 나머지는 리뷰 결과와 함께 확인을 요청합니다."
        }

        private fun describe(counts: AutoMergeCounts): String? = with(counts) {
            val after: String = if (mergedByServer == 0) "" else " 병합한 뒤의 CI는 통과 ${passedAfter}개, 실패 ${failedAfter}개, 알 수 없음 ${unknownAfter}개입니다."
            listOfNotNull(
                share?.let { "자동 병합 여부를 확인한 ADE의 PR 중 ${merged}개가 병합됐고, 그중 ${mergedByServer}개($it%)는 ADE가 자동 병합했습니다.$after" },
                "외부 PR은 ADE가 ${outside}개를 병합했습니다.".takeIf { outside > 0 },
            ).joinToString(" ").ifEmpty { null }
        }

        private fun labelOf(outside: OutsideReview): String = when (outside) {
            OutsideReview.OFF -> "맡지 않음"
            OutsideReview.REVIEW -> "판정만"
            OutsideReview.MERGE -> "판정하고 병합"
        }

        private fun labelOf(scope: MergeScope): String = when (scope) {
            MergeScope.DOCUMENTS -> "문서만"
            MergeScope.SMALL_CHANGES -> "T1, T2까지"
        }

        private fun labelOf(method: MergeMethod): String = when (method) {
            MergeMethod.MERGE -> "Merge commit"
            MergeMethod.SQUASH -> "Squash and merge"
        }
    }
}

// 켜기 전에 보여 줄 열린 PR.
class AutoMergePreview(
    val summary: String,
    val rows: List<AutoMergePreviewRow>,
) {
    companion object {
        fun of(forecasts: List<AutoMergeForecast>, policy: AutoMergePolicy, site: GitHubSite): AutoMergePreview {
            val counts: String = MergeOutlook.entries.map { outlook -> outlook to forecasts.count { it.outlook == outlook } }.filter { it.second > 0 }.joinToString(", ") { (outlook, count) -> "${outlook.label} $count" }
            val branches: String = forecasts.map { it.task.baseBranch }.distinct().joinToString()
            // 켜져 있는데 따르지 않는 PR이 있으면 목표로 연 PR만 병합하는 것이다.
            val change: String = if (policy.enabled) "규칙의 '병합할 PR'을 '모든 PR'로 바꾸면" else "켜면"
            return AutoMergePreview(
                summary = "$change ADE가 ${branches}에 ${if (!policy.enabled && policy.goalOnly) "목표로 " else ""}연 PR ${forecasts.size}개가 바로 이 규칙을 따릅니다($counts). 5분 안에 본 것이라 병합 후보도 CI나 리뷰에서 멈출 수 있습니다.",
                rows = forecasts.sortedBy { it.outlook }.map { AutoMergePreviewRow.of(it, site) },
            )
        }
    }
}

class AutoMergePreviewRow(
    val taskId: String,
    val number: Int,
    val href: String,
    // 예: #12 (auth)
    val issue: String,
    val badge: Badge,
    val reason: String,
) {
    companion object {
        fun of(forecast: AutoMergeForecast, site: GitHubSite) = with(forecast) {
            AutoMergePreviewRow(
                task.id.value, pullRequest.number, site.pullRequest(task.repo, pullRequest.number), issueOf(task),
                Badge(outlook.label, when (outlook) { MergeOutlook.CANDIDATE -> "good"; MergeOutlook.HELD -> "warning"; MergeOutlook.UNKNOWN -> "plain" }),
                reason.replace("`", ""),
            )
        }
    }
}

private val MergeOutlook.label: String
    get() = when (this) {
        MergeOutlook.CANDIDATE -> "병합 후보"
        MergeOutlook.HELD -> "직접 확인"
        MergeOutlook.UNKNOWN -> "확인 전"
    }

private fun issueOf(task: Task): String = if (task.kind == TaskKind.REVIEW) "외부 PR" else "#${task.issueNumber}${task.scope?.let { " ($it)" }.orEmpty()}"

// 스스로 병합했거나 사람에게 넘긴 PR 하나.
class AutoMergeRow(
    val taskId: String,
    val number: Int,
    val href: String,
    // 예: 이슈 #12 (auth)
    val issue: String,
    val at: Moment,
    // 넘긴 이유나, 병합한 뒤의 CI.
    val note: String,
    val revertHref: String?,
    // 리뷰한 에이전트가 쓴 글.
    val report: RenderedText?,
) {
    companion object {
        fun of(record: AutoMergeRecord, site: GitHubSite, times: Times) = with(record) {
            AutoMergeRow(
                task.id.value, pullRequest.number, site.pullRequest(task.repo, pullRequest.number), issueOf(task),
                times.moment(if (state.status == AutoMergeStatus.MERGED) state.updatedAt else state.headSince),
                note = when (state.after) {
                    null -> state.reason.orEmpty().replace("`", "")
                    AfterMerge.WATCHING -> "병합한 뒤의 CI를 보고 있습니다."
                    AfterMerge.PASSED -> "병합한 뒤의 CI도 통과했습니다."
                    AfterMerge.UNKNOWN -> "병합한 뒤의 CI는 없거나 취소되어 알 수 없습니다."
                    AfterMerge.FAILED -> "병합한 뒤 CI가 실패했습니다. ${state.revertFailure?.let { "롤백 PR은 생성하지 않았습니다. ${it.replace("`", "")}" }.orEmpty()}".trim()
                },
                state.revertUrl, report?.let { RenderedText.of(it) },
            )
        }
    }
}

// 화면에 적은 규칙. 거절됐을 때 그대로 다시 보여 주려고 적은 글을 그대로 둔다.
class AutoMergeForm(
    val enabled: Boolean,
    // 이 칸이 없던 화면에서 보냈으면 없다. 지금의 값을 지킨다.
    val goalOnly: Boolean?,
    val scope: String?,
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
            MergeMethod.entries.find { it.name == method } ?: reject("병합 방식을 고릅니다."),
            maxFiles.trim().toIntOrNull() ?: reject("최대 변경 파일 수는 숫자로 적습니다."),
            maxLines.trim().toIntOrNull() ?: reject("최대 변경 줄 수는 숫자로 적습니다."),
            protectedPaths.lines().map { it.trim() }.filter { it.isNotEmpty() },
            version,
            goalOnly = goalOnly ?: false,
            scope = if (scope == null) AutoMergePolicy.DEFAULT.scope else MergeScope.entries.find { it.name == scope } ?: reject("자동 병합 범위를 고릅니다."),
        )
    }

    companion object {
        fun of(policy: AutoMergePolicy) = with(policy) { AutoMergeForm(enabled, goalOnly, scope.name, reviewer.orEmpty(), method.name, "$maxFiles", "$maxLines", protectedPaths.joinToString("\n")) }
    }
}
