package com.ade.api.ui

import com.ade.domain.GitHubSite
import com.ade.domain.IssueFlow
import com.ade.domain.IssueFlowMode
import com.ade.domain.IssueFlowObstacle
import com.ade.domain.IssueLabel
import com.ade.domain.IssueTriage
import com.ade.domain.MergeGrade
import com.ade.domain.Project
import com.ade.domain.ProjectState
import com.ade.domain.TriageResult
import com.ade.domain.TriageStatus
import com.ade.domain.TriagedIssue

// 프로젝트의 이슈 자동 처리에 보여 줄 것.
class IssueFlowPage(
    val head: ProjectHead,
    val badge: Badge,
    // 지금 어떻게 동작하는지.
    val status: String,
    val choices: List<IssueFlowChoice>,
    // 지금 선택한 것 말고 고를 것이 있는지. 없으면 저장 버튼을 두지 않는다.
    val savable: Boolean,
    // 켤 수 없는 이유와 해결할 곳. 켤 수 있으면 없다.
    val obstacle: IssueFlowNotice?,
    val limit: String,
    // 예: 최근 24시간 3/30개
    val usage: String,
    // 상한에 도달했으면 기다리는 이슈가 언제 분류되는지. 아니면 없다.
    val waiting: String?,
    // 목록에 무엇이 있는지와 등급의 뜻.
    val guide: String,
    // 분류한 이슈가 없을 때의 안내.
    val empty: String,
    val rows: List<TriageRow>,
) {
    companion object {
        // chosen은 저장하지 못한 값이다. 없으면 저장된 값을 채운다.
        fun of(flow: IssueFlow, chosen: IssueFlowMode?, site: GitHubSite, times: Times): IssueFlowPage {
            val current: IssueFlowMode = flow.policy.mode
            val obstacle: IssueFlowNotice? = obstacleOf(flow.project, flow.obstacle)
            val choices: List<IssueFlowChoice> = IssueFlowMode.entries.map { mode ->
                // 고른 채로 막으면 browser가 값을 보내지 않는다. 고른 것은 그대로 두고, 저장할 때 서버가 이유를 알려 준다.
                val isSelected: Boolean = mode == (chosen ?: current)
                IssueFlowChoice(mode.name, mode.label, describe(mode), isSelected, isDisabled = !isSelected && mode != IssueFlowMode.OFF && obstacle != null)
            }
            return IssueFlowPage(
                head = ProjectHead.of(flow.project, ProjectSection.TRIAGE, site),
                badge = Badge(current.label, if (current == IssueFlowMode.OFF) "plain" else "good"),
                status = flow.policy.since?.let { "${times.moment(it).full} 이후에 등록된 이슈를 분류합니다. 그 전에 등록된 이슈는 분류하지 않습니다." } ?: "새 이슈를 분류하지 않습니다.",
                choices = choices,
                savable = choices.any { it.value != current.name && !it.isDisabled },
                obstacle = obstacle,
                limit = "켠 뒤에 등록된 이슈만 24시간에 ${flow.perDay}개까지 분류합니다. 분류할 때마다 에이전트 비용이 발생합니다.",
                usage = "최근 24시간 ${flow.startedLastDay}/${flow.perDay}개",
                waiting = if (current != IssueFlowMode.OFF && flow.startedLastDay >= flow.perDay) "24시간 상한에 도달했습니다. 대기 중인 이슈는 여유가 생기면 이어서 분류합니다." else null,
                guide = "분류했거나 'ade' 라벨로 맡긴 이슈를 최근에 등록된 것부터 ${IssueFlow.MAX_RECENT}개까지 표시합니다. 등급은 예상되는 변경의 크기입니다: ${MergeGrade.entries.joinToString(", ") { "${it.name}(${it.label})" }}.",
                empty = if (current == IssueFlowMode.OFF) "아직 분류한 이슈가 없습니다. 위에서 '${IssueFlowMode.TRIAGE.label}'을 선택하고 저장하면 그 뒤에 등록된 이슈부터 분류합니다."
                else "아직 분류한 이슈가 없습니다. 1분마다 새 이슈를 확인하고, 분류를 시작하면 여기에 표시합니다.",
                rows = flow.recent.map { TriageRow.of(it, flow.project, site, times) },
            )
        }

        private fun describe(mode: IssueFlowMode): String = when (mode) {
            IssueFlowMode.OFF -> "새 이슈를 확인하지 않습니다. 작업할 이슈는 직접 맡깁니다."
            IssueFlowMode.TRIAGE -> "AI가 새 이슈의 종류, 등급, 결론을 정하고 GitHub 이슈에 라벨과 이유를 남깁니다. 작업은 이슈에 'ade' 라벨을 붙이면 시작합니다."
            IssueFlowMode.AUTO -> "새 이슈를 분류한 뒤, 저장소에 쓰기 권한이 있는 사람이 등록한 작은 이슈(T1, T2)는 ADE가 바로 작업을 시작합니다. ADE 화면에서 등록한 작은 이슈와, 그런 이슈를 작업하다가 ADE가 발견해 등록한 작은 이슈도 바로 시작합니다. 저장소에 INTENT.md가 있으면 완료 조건이 없는 T2 이슈는 바로 시작하지 않고, 완료 조건의 초안을 보여 드린 뒤 승인받아 시작합니다. 나머지 이슈는 'ade' 라벨을 붙이면 시작합니다. 켠 뒤에 분류한 이슈부터 적용되므로, 이미 분류한 이슈에도 라벨을 직접 붙여 주세요."
        }

        private fun obstacleOf(project: Project, obstacle: IssueFlowObstacle?): IssueFlowNotice? = when {
            project.state == ProjectState.ARCHIVED -> IssueFlowNotice("보관한 프로젝트라 켤 수 없습니다. 개요에서 '복원'을 눌러 주세요.", StepLink("개요 보기", "/ui/projects/${project.id.value}"))
            obstacle == null -> null
            else -> IssueFlowNotice(
                obstacle.reason,
                when (obstacle.kind) {
                    IssueFlowObstacle.Kind.NO_AGENT -> StepLink("에이전트 추가", "/ui/agents/new")
                    IssueFlowObstacle.Kind.NOT_CLAUDE_CODE -> StepLink("설정 보기", "/ui/projects/${project.id.value}/settings")
                    IssueFlowObstacle.Kind.NO_RESOURCE -> StepLink("에이전트와 자원 보기", "/ui/agents")
                },
            )
        }
    }
}

class IssueFlowChoice(
    val value: String,
    val label: String,
    // 선택하면 무엇이 달라지는지.
    val description: String,
    val isSelected: Boolean,
    val isDisabled: Boolean,
)

class IssueFlowNotice(
    val text: String,
    val link: StepLink,
)

// 분류했거나 `ade` 라벨로 맡긴 이슈 하나.
class TriageRow(
    val number: Int,
    val href: String,
    // 아직 모르면 없다.
    val title: String?,
    val badge: Badge,
    // 분류한 이유나, 분류하지 못한 이유. 외부인의 이슈를 읽고 모델이 쓴 글이라 HTML이나 Markdown으로 그리지 않는다.
    val note: String?,
    // 아래의 결과는 분류를 마친 이슈에만 있다.
    val kind: String?,
    val grade: String?,
    val decision: String?,
    // 사람이 답해야 진행할 수 있는 결론인지.
    val needsPerson: Boolean,
    // 중복이면 먼저 등록된 이슈.
    val duplicate: IssueLink?,
    // `ade` 라벨로 마지막에 시작한 작업의 화면. 시작한 적이 없으면 없다.
    val task: String?,
    // 마지막에 붙인 `ade` 라벨로 작업을 시작하지 않은 이유.
    val refusal: String?,
    // 답을 기다리는 질문의 화면. 없으면 null이다.
    val question: String?,
    // 추정 비용. 아직 모르면 없다.
    val cost: String?,
    val at: Moment,
) {
    companion object {
        fun of(issue: TriagedIssue, project: Project, site: GitHubSite, times: Times): TriageRow {
            // 저장소의 이름은 분류한 뒤에 바뀌었을 수 있어 지금의 이름을 쓴다.
            fun linkTo(number: Int) = IssueLink(number, site.issue(project.repository.name, number))
            val triage: IssueTriage? = issue.triage
            val result: TriageResult? = triage?.result
            return TriageRow(
                issue.number, linkTo(issue.number).href, issue.title, triage?.let { Badge(it.status.label, it.status.tone) } ?: Badge("분류 안 함", "plain"), triage?.let { noteOf(it, times) },
                result?.kind?.name(), result?.grade?.name, result?.decision?.label, result?.decision?.needsPerson ?: false, result?.duplicateOf?.let { linkTo(it) },
                issue.task?.let { "/ui/tasks/${it.value}" }, issue.assignment?.refusal, issue.question?.let { "/ui/inquiries/${it.value}" },
                triage?.estimatedCostUsd?.let { usd(it) }, times.moment(checkNotNull(triage?.let { it.finishedAt ?: it.startedAt ?: it.createdAt } ?: issue.assignment?.createdAt)),
            )
        }

        private fun noteOf(triage: IssueTriage, times: Times): String? = with(triage) {
            when (status) {
                TriageStatus.DONE -> result?.reason
                TriageStatus.FAILED, TriageStatus.CLOSED, TriageStatus.SKIPPED -> failureReason
                TriageStatus.WAITING -> failureReason?.let { "${nextAttemptAt?.let { at -> "${times.moment(at).adverb} 다시 시도합니다." } ?: "다시 시도합니다."} 직전에 실패한 이유: $it" }
                TriageStatus.RUNNING -> null
            }
        }

        private val TriageStatus.tone: String
            get() = when (this) {
                TriageStatus.WAITING, TriageStatus.CLOSED, TriageStatus.SKIPPED -> "plain"
                TriageStatus.RUNNING -> "running"
                TriageStatus.DONE -> "good"
                TriageStatus.FAILED -> "critical"
            }

        private fun IssueLabel.name(): String = when (this) {
            IssueLabel.BUG -> "버그"
            IssueLabel.ENHANCEMENT -> "기능 개선"
            IssueLabel.DOCUMENTATION -> "문서"
            IssueLabel.QUESTION -> "질문"
            // 종류가 아닌 라벨은 분류의 결과에 들어오지 않는다(TriageResult).
            else -> text
        }
    }
}

class IssueLink(
    val number: Int,
    val href: String,
)
