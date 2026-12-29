package com.ade.api.ui

import com.ade.api.ProjectTaskBody
import com.ade.domain.AnalysisEntry
import com.ade.domain.AnswerState
import com.ade.domain.CiStatus
import com.ade.domain.FiledIssue
import com.ade.domain.FiledIssueStatus
import com.ade.domain.GitHubSite
import com.ade.domain.IssueDraft
import com.ade.domain.IssueSource
import com.ade.domain.IssueWork
import com.ade.domain.IssuesUnreadableException
import com.ade.domain.ListedIssue
import com.ade.domain.OverlapKind
import com.ade.domain.Project
import com.ade.domain.ProjectIssue
import com.ade.domain.ProjectIssues
import com.ade.domain.ProjectState
import com.ade.domain.PullRequest
import com.ade.domain.PullRequestState
import com.ade.domain.TaskKind
import com.ade.domain.TaskStage
import com.ade.domain.TaskStatus
import com.ade.domain.TaskSummary
import com.ade.domain.WorkOverlap
import com.ade.domain.WorkReadiness
import java.util.UUID

// 프로젝트의 열린 이슈 목록에 보여 줄 것.
class ProjectIssuesPage(
    val head: ProjectHead,
    // GitHub에서 읽지 못했으면 그 이유. issues는 비어 있다.
    val failure: String?,
    // 일을 맡을 수 없는 프로젝트면 없다.
    val form: IssueForm?,
    // 등록하기로 했지만 GitHub에 없는 이슈.
    val unfiled: List<UnfiledRow>,
    // 지금은 어느 이슈도 맡길 수 없으면 그 이유.
    val blocked: String?,
    // 지금 보는 쪽. 1부터 센다. 이 목록에서 맡긴 뒤 돌아올 때 쓴다.
    val number: Int,
    val issues: List<IssueRow>,
    // 지금 보는 쪽의 주소. 다시 읽을 때 쓴다.
    val href: String,
    val previousHref: String?,
    val nextHref: String?,
) {
    companion object {
        // hidden은 등록하지 못해 form에 다시 보여 주는 것이다. 목록에서 또 보여 주지 않는다.
        fun of(found: ProjectIssues, input: IssueInput, site: GitHubSite, times: Times, hidden: String? = null): ProjectIssuesPage {
            val base = "/ui/projects/${found.project.id.value}/issues"
            // number는 1부터 센다.
            fun href(number: Int): String = if (number > 1) "$base?page=$number" else base
            return ProjectIssuesPage(
                ProjectHead.of(found.project, ProjectSection.ISSUES, site), found.failure?.let { messageOf(it) },
                form = if (found.project.state == ProjectState.READY || input.unsent) IssueForm(input, isPublic = !found.project.repository.isPrivate) else null,
                unfiled = found.unfiled.filter { it.id != hidden }.map { UnfiledRow.of(it, times) },
                blockedOf(found), number = found.page + 1,
                found.issues.map { IssueRow.of(it, base, isReady(found.taskReadiness), times) },
                href = href(found.page + 1),
                previousHref = if (found.page > 0) href(found.page) else null,
                nextHref = if (found.hasNext) href(found.page + 2) else null,
            )
        }

        // 고를 것이 없을 때만 목록에서 바로 맡긴다. 기본 에이전트가 없거나 쓸 자원이 없으면 이슈를 열어 고른다.
        private fun isReady(readiness: WorkReadiness): Boolean = readiness.obstacle == null && readiness.defaultProblem == null

        private fun blockedOf(found: ProjectIssues): String? = when {
            found.issues.isEmpty() || isReady(found.taskReadiness) -> null
            found.taskReadiness.obstacle != null -> messageOf(found.taskReadiness.obstacle, found.project.state, "작업")
            else -> defaultCauseOf(found.taskReadiness)?.let { "$it 여기에서 바로 맡길 수 없습니다. 이슈를 열어 에이전트를 고릅니다." }
        }

        fun messageOf(failure: IssuesUnreadableException): String =
            if (failure.isTemporary) "GitHub에 닿지 않거나 호출 한도에 걸려 이슈를 읽지 못했습니다. 잠시 뒤 다시 읽습니다."
            else "GitHub에서 이슈를 읽을 수 없습니다. App이 이 저장소를 볼 수 있는지, 저장소가 이슈를 쓰는지 확인합니다."
    }
}

// 이슈를 등록하는 칸에 보낸 것. 거절되면 적은 그대로 다시 보여 준다.
class IssueInput(
    val title: String = "",
    val body: String = "",
    val key: String = UUID.randomUUID().toString(),
    val unsent: Boolean = false,
) {
    fun withNewKey() = IssueInput(title, body, unsent = unsent)
}

class IssueForm(
    val input: IssueInput,
    val isPublic: Boolean,
) {
    val maxTitle: Int get() = IssueDraft.MAX_TITLE_LENGTH
    val maxBody: Int get() = IssueDraft.MAX_BODY_LENGTH
}

// 등록하기로 했지만 GitHub에 없는 이슈 하나.
class UnfiledRow(
    val id: String,
    val title: String,
    val body: String,
    val badge: Badge,
    // 왜 아직 없는지, 어떻게 되는지.
    val note: String,
    // 같은 이슈가 있어 등록하지 않았으면 그것.
    val duplicateOf: Int?,
    val created: Moment,
) {
    companion object {
        fun of(issue: FiledIssue, times: Times): UnfiledRow {
            val origin: String = when (issue.source) {
                is IssueSource.Screen -> "이 화면에서 등록했습니다."
                is IssueSource.Work -> "#${issue.source.number} 작업 중에 발견했습니다."
            }
            val (badge: Badge, state: String) = when (issue.status) {
                FiledIssueStatus.REFUSED -> Badge("등록 실패", "critical") to "GitHub가 받지 않았습니다. ${issue.reason.orEmpty()} 확인한 뒤 위에서 다시 등록해 주세요."
                FiledIssueStatus.DUPLICATE -> Badge("이미 있음", "plain") to issue.reason.orEmpty()
                else -> Badge("등록 대기", "warning") to "${issue.reason?.let { "$it " }.orEmpty()}ADE가 이어서 등록합니다."
            }
            return UnfiledRow(issue.id, issue.draft.title, issue.draft.text, badge, "$origin $state", issue.duplicateOf, times.moment(issue.createdAt))
        }
    }
}

class IssueRow(
    val number: Int,
    val title: String,
    val href: String,
    val author: String,
    val updated: Moment,
    // 맡길 수 없는 이슈면 그 이유.
    val note: String?,
    // 새로 맡긴 작업 몇 개와 마지막 분석.
    val works: List<IssueWorkLink>,
    // 분석이 여럿이면 모두 몇 개인지. 마지막 것에 정할 것이 없어도 앞의 것에 남아 있을 수 있다.
    val analyses: IssueAnalyses?,
    // 보여 주지 않은 작업의 수. 분석은 위에서 모두 센다.
    val more: Int,
    // 목록에서 바로 맡길 때 쓰는 key. 같은 화면에서 두 번 눌러도 한 번만 접수한다. 이미 맡긴 작업이나 겹치는 분석이 있거나 맡길 수 없으면 없다.
    val key: String?,
) {
    companion object {
        private const val MAX_WORKS = 3

        fun of(work: IssueWork, base: String, isReady: Boolean, times: Times): IssueRow = with(work.issue) {
            val latest: List<AnalysisEntry> = work.analyses.take(1)
            // 작업이 많아도 마지막 분석은 보인다.
            val works: List<IssueWorkLink> = work.tasks.take(MAX_WORKS - latest.size).map { IssueWorkLink.of(it) } + latest.map { IssueWorkLink.of(it) }
            IssueRow(
                number, title, "$base/$number", author.login, times.moment(updatedAt), if (isGoal) "목표의 이슈입니다. 나눈 이슈에 맡깁니다." else "저장소에 권한이 없는 사람이 쓴 이슈라 여기서는 맡길 수 없습니다. 내용을 확인하고 GitHub에서 'ade' 라벨을 붙이면 맡길 수 있습니다.".takeUnless { isAssignable },
                works, IssueAnalyses.of(work.analyses, "$base/$number"), more = work.tasks.size - (works.size - latest.size),
                key = if (isReady && isAssignable && work.tasks.isEmpty() && work.overlaps.isEmpty()) WorkInput().key else null,
            )
        }
    }
}

// 이슈 하나의 분석이 모두 몇 개인지.
class IssueAnalyses(
    val label: String,
    // 이슈의 화면에서 분석을 모아 둔 곳.
    val href: String,
    // 정할 것이 남은 분석이 있으면 그 수.
    val badge: Badge?,
) {
    companion object {
        fun of(entries: List<AnalysisEntry>, issue: String): IssueAnalyses? {
            val undecided: Int = entries.count { needsDecision(it) }
            return if (entries.size < 2) null else IssueAnalyses("분석 ${entries.size}개", "$issue#analyses", if (undecided == 0) null else Badge("정할 것 ${undecided}개", "warning"))
        }

        // 사람이 정할 것이 남은 분석인지. 목록에서 세는 것(ProjectSql.UNDECIDED)과 같아야 한다.
        private fun needsDecision(entry: AnalysisEntry): Boolean = entry.undecided > 0 || entry.answerState == AnswerState.WAITING
    }
}

// 이슈에 맡긴 작업이나 분석 하나.
class IssueWorkLink(
    val id: String,
    // 예: 작업 auth, 계획, 분석
    val label: String,
    val href: String,
    val badge: Badge,
) {
    companion object {
        fun of(summary: TaskSummary) = with(summary.task) { IssueWorkLink(id.value, if (kind == TaskKind.PLAN) "계획" else listOfNotNull("작업", scope).joinToString(" "), "/ui/tasks/${id.value}", Badge.of(this, summary.pullRequest?.state)) }

        fun of(entry: AnalysisEntry) = with(entry.analysis) { IssueWorkLink(id.value, "분석", "/ui/analyses/${id.value}", Badge.of(status, entry.proposals, entry.undecided, entry.answerState)) }
    }
}

// 이슈 하나에 맡긴 일을 보고 새로 맡기는 화면.
class ProjectIssuePage(
    val head: ProjectHead,
    val number: Int,
    // GitHub에서 읽지 못했으면 없다.
    val title: String?,
    val badge: Badge?,
    val author: String?,
    val updated: Moment?,
    val issueHref: String,
    val failure: String?,
    val taskForm: TaskWorkForm,
    // 고친 것을 ADE가 확인할 명령. 아직 모르면 없고, 하나도 정하지 않았으면 비어 있다.
    val checks: List<CheckFact>?,
    val analysisForm: AnalysisWorkForm,
    val tasks: ProjectTaskTable,
    val analyses: List<AnalysisRow>,
) {
    companion object {
        // input은 거절된 요청에 적었던 것이다.
        fun of(found: ProjectIssue, input: WorkInput, site: GitHubSite, times: Times): ProjectIssuePage {
            val project: Project = found.project
            val needsScope: Boolean = found.overlaps.any { it.takesWholeIssue }
            return ProjectIssuePage(
                head = ProjectHead.of(project, ProjectSection.ISSUES, site),
                number = found.number,
                title = found.issue?.title,
                badge = found.issue?.let { if (it.isOpen) Badge("열림", "good") else Badge("닫힘", "plain") },
                author = found.issue?.author?.login,
                updated = found.issue?.let { times.moment(it.updatedAt) },
                issueHref = site.issue(project.repository.name, found.number),
                failure = found.failure?.let { ProjectIssuesPage.messageOf(it) },
                taskForm = TaskWorkForm(
                    blocked = blockedOf(found, found.taskReadiness, "작업"),
                    blockedLink = blockedLinkOf(found, found.taskReadiness),
                    agents = agentsOf(found.taskReadiness, input.task?.agent),
                    detailed = usableDefaultOf(found.taskReadiness).let { default -> default == null || input.task?.agent.orEmpty().ifEmpty { default } != default } || input.task?.isDetailed == true || needsScope,
                    priors = found.priors.map { Choice(it.task.id.value, "${labelOf(it)} (${conditionOf(it, found.number)})", it.task.id.value in input.task?.after.orEmpty(), scope = if (it.task.issueNumber == found.number) it.task.scope ?: "*" else null) } +
                        // 거절되는 사이에 목록에서 빠졌어도 남긴다. 빼면 말없이 "기다리지 않음"이 된다.
                        input.task?.after.orEmpty().filter { after -> found.priors.none { it.task.id.value == after } }.map { Choice(it, "고른 작업 (이미 끝났거나 고를 수 없음)", true) },
                    overlaps = found.overlaps.map { OverlapRow.of(it, project.repository.name, site) },
                    isSeparate = found.overlaps.any { it.kind.isBlocking },
                    needsScope = needsScope,
                    acknowledged = found.overlaps.joinToString(",") { it.mark },
                    form = input.task ?: TaskInput(),
                    unsent = input.task != null,
                    key = input.key,
                ),
                checks = found.checks?.map { CheckFact(it.command, placeOf(it)) },
                analysisForm = AnalysisWorkForm(
                    blocked = blockedOf(found, found.analysisReadiness, "분석"),
                    blockedLink = blockedLinkOf(found, found.analysisReadiness),
                    agents = if (found.analysisReadiness.agents.isEmpty() && input.analyst == null) emptyList() else agentsOf(found.analysisReadiness, input.analyst),
                    // 맡길 수 없으면 그 이유만 보인다.
                    note = noteOf(found.analysisReadiness).takeIf { blockedOf(found, found.analysisReadiness, "분석") == null },
                    unsent = input.analyst != null,
                    key = input.key,
                ),
                // 제목은 화면의 맨 위에 있다.
                tasks = ProjectTaskTable(project.repository.name, found.tasks.map { TaskRow.of(it, site, times, showsTitle = false) }),
                analyses = found.analyses.map { AnalysisRow.of(it, times) },
            )
        }

        private fun blockedOf(found: ProjectIssue, readiness: WorkReadiness, work: String): String? {
            val issue: ListedIssue? = found.issue
            return when {
                readiness.obstacle != null -> messageOf(readiness.obstacle, found.project.state, work)
                issue == null && found.failure == null -> "이 번호의 이슈가 없거나, 이슈가 아니라 PR입니다."
                issue != null && issue.isGoal -> "ADE가 여러 이슈로 나누어 하는 목표의 이슈라 따로 맡길 수 없습니다. 나눈 이슈에 맡깁니다."
                issue != null && !issue.author.trusted -> "저장소에 권한이 없는 사람이 쓴 이슈라 여기서는 맡길 수 없습니다. 이슈 자동 처리를 켜고, 내용을 확인한 뒤 GitHub에서 'ade' 라벨을 붙이면 맡길 수 있습니다."
                // 닿지 않는 것뿐이면 맡겨도 된다. 실행할 때 GitHub를 기다린다.
                found.failure != null && !found.failure.isTemporary -> "이슈를 읽을 수 없어 맡길 수 없습니다."
                else -> null
            }
        }

        private fun blockedLinkOf(found: ProjectIssue, readiness: WorkReadiness): StepLink? = readiness.obstacle?.let { linkOf(it, found.project.state, found.project.id) }

        // 이슈의 댓글로는 되지 않는 이유와, 고르면 안 되는 에이전트가 있는지.
        private fun noteOf(readiness: WorkReadiness): String? = listOfNotNull(
            defaultProblemOf(readiness)?.let { "$it 여기에서는 에이전트를 골라 맡길 수 있습니다." },
            if ((readiness.stuck - readiness.over).isEmpty()) null else "자원 없음이라고 적힌 에이전트는 쓸 자원이 없어 맡겨도 실행하지 못합니다.",
            if (readiness.over.isEmpty()) null else "${RESOURCE_OVER}이라고 적힌 에이전트는 맡겨도 시작하지 않습니다. $EXTEND_RESOURCE",
        ).joinToString(" ").ifEmpty { null }

        // 실행할 수 없는 기본 에이전트를 골라 두지 않는다. 사람이 고르게 한다.
        private fun usableDefaultOf(readiness: WorkReadiness): String? = readiness.defaultAgent?.takeIf { it !in readiness.stuck }

        private fun agentsOf(readiness: WorkReadiness, chosen: String?): List<Choice> {
            fun labelOf(name: String): String =
                listOfNotNull("기본".takeIf { name == readiness.defaultAgent }, if (name in readiness.over) RESOURCE_OVER else "자원 없음".takeIf { name in readiness.stuck }).let { if (it.isEmpty()) name else "$name (${it.joinToString()})" }
            val selected: String? = chosen?.takeIf { it.isNotEmpty() } ?: usableDefaultOf(readiness)
            return (if (selected == null) listOf(Choice("", "선택", true)) else emptyList()) +
                readiness.agents.map { Choice(it, labelOf(it), it == selected) } +
                // 고른 것이 없어졌어도 말없이 기본으로 바꾸지 않는다.
                listOfNotNull(selected?.takeIf { it !in readiness.agents }?.let { Choice(it, "$it (고를 수 없음)", true) })
        }

        // 고르면 언제 시작할 수 있는지. 그대로 두면 끝나지 않는 이유가 있으면 함께 적는다.
        private fun conditionOf(summary: TaskSummary, issueNumber: Int): String {
            // 고치다 실패했거나 취소했어도 PR을 병합하면 시작한다.
            val opened: PullRequest? = summary.pullRequest?.takeIf { it.state == PullRequestState.OPEN }
            return listOfNotNull(
                if (summary.task.status == TaskStatus.FAILED || summary.task.status == TaskStatus.CANCELED) "PR 열림" else summary.stage.label,
                "충돌".takeIf { opened?.conflicted == true },
                "CI 실패".takeIf { opened?.ciStatus == CiStatus.FAILED },
                "선행 작업이 멈춤".takeIf { summary.blockers.any { it.isStopped } },
                "범위가 달라야 함".takeIf { summary.task.issueNumber == issueNumber },
            ).joinToString()
        }

        private fun labelOf(summary: TaskSummary): String = with(summary.task) { listOfNotNull("#$issueNumber", summary.title, scope).joinToString(" ") }
    }
}

class TaskWorkForm(
    // 맡길 수 없으면 그 이유. 버튼을 누를 수 없게 한다.
    val blocked: String?,
    // 이 이슈의 탓이 아니면 그것을 풀러 갈 곳.
    val blockedLink: StepLink?,
    val agents: List<Choice>,
    // 고르거나 고른 것이 있으면 그 칸을 펼쳐 둔다.
    val detailed: Boolean,
    // 먼저 끝나야 할 작업으로 고를 수 있는 것. 여럿을 고를 수 있다.
    val priors: List<Choice>,
    // 이 이슈에 이미 맡긴 일. 없으면 비어 있고 화면에도 없다.
    val overlaps: List<OverlapRow>,
    // 맡기면 그 일과 따로 하나 더 하게 된다. 답하지 않은 질문뿐이면 아니다.
    val isSeparate: Boolean,
    // 이슈 전체를 맡은 작업이 진행 중이라, 범위를 적어야 따로 맡길 수 있다.
    val needsScope: Boolean,
    // 그 값(WorkOverlap.mark). 화면에서 본 것이라고 함께 보낸다. 보낼 때 더 있으면 서버가 접수하지 않는다.
    val acknowledged: String,
    val form: TaskInput,
    // 거절되어 다시 보여 주는 것이다.
    val unsent: Boolean,
    // 화면을 열 때마다 새로 만든다. 같은 화면에서 두 번 보내도 한 번만 접수한다.
    val key: String,
)

class AnalysisWorkForm(
    val blocked: String?,
    val blockedLink: StepLink?,
    // 분석을 맡는 에이전트를 하나도 등록하지 않았으면 비어 있다. 이유만 보인다.
    val agents: List<Choice>,
    // 고를 때 알아야 할 것.
    val note: String?,
    val unsent: Boolean,
    val key: String,
)

// 거절됐을 때 그대로 다시 보여 줄 것. 보내지 않은 form의 것은 없다.
class WorkInput(
    val task: TaskInput? = null,
    val analyst: String? = null,
    val key: String = UUID.randomUUID().toString(),
)

// 작업을 맡기는 칸. 적지 않은 것은 빈 글이다.
class TaskInput(
    val key: String = "",
    val agent: String = "",
    val instruction: String = "",
    val scope: String = "",
    // 먼저 끝나야 할 작업의 id. 고른 만큼 온다.
    val after: List<String> = emptyList(),
    // 화면에 보여 준 이미 맡긴 일(WorkOverlap.mark). ","로 잇는다.
    val acknowledged: String = "",
) {
    // 범위와 순서까지 적었는지. 적었으면 그 칸을 펼쳐 둔다.
    val isDetailed: Boolean get() = scope.isNotEmpty() || after.isNotEmpty()

    fun toBody(issueNumber: Int) = ProjectTaskBody(issueNumber, scope.trim().ifEmpty { null }, fromTextarea(instruction), agent.ifEmpty { null }, after, acknowledged.split(',').filter { it.isNotEmpty() })
}

// 이 이슈에 이미 맡긴 일 하나와, 새로 맡기는 대신 할 수 있는 것.
class OverlapRow(
    val id: String,
    // 예: PR #7, 작업 auth, 분석
    val label: String,
    val href: String,
    // GitHub의 주소면 새 창에서 연다.
    val isExternal: Boolean,
    val note: String,
) {
    companion object {
        fun of(overlap: WorkOverlap, repo: String, site: GitHubSite): OverlapRow = with(overlap) {
            fun ofPullRequest(note: String) = OverlapRow(id, listOfNotNull("PR #$pullRequestNumber", scopes.single()).joinToString(" "), site.pullRequest(repo, checkNotNull(pullRequestNumber)), isExternal = true, note)
            fun ofAnalysis(note: String) = OverlapRow(id, "분석", "/ui/analyses/$id", isExternal = false, note)
            when (kind) {
                OverlapKind.PULL_REQUEST -> ofPullRequest("열려 있습니다. 수정할 내용이 있으면 PR에 /ade로 시작하는 댓글을 작성해 주세요.")
                OverlapKind.MERGED -> ofPullRequest("병합됐습니다.")
                OverlapKind.TASK -> OverlapRow(id, listOfNotNull("작업", scopes.single()).joinToString(" "), "/ui/tasks/$id", isExternal = false, if (takesWholeIssue) "이슈 전체를 맡아 아직 끝나지 않았습니다." else "아직 끝나지 않았습니다. 함께 맡기려면 범위를 다르게 적습니다.")
                OverlapKind.ANALYSIS -> ofAnalysis("분석하고 있습니다. 끝나면 제안을 골라 맡길 수 있습니다.")
                OverlapKind.PROPOSALS -> ofAnalysis("검토하지 않은 제안이 있습니다. 모두 수락하거나 제외하면 여기에 나오지 않습니다.")
                OverlapKind.QUESTIONS -> ofAnalysis("답하지 않은 질문이 있습니다. 답하면 이어서 분석합니다. 여기서 작업을 맡기면 더 묻지 않습니다.")
            }
        }
    }
}
