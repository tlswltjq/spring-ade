package com.ade.api.ui

import com.ade.domain.AnalysisBoard
import com.ade.domain.AnalysisEntry
import com.ade.domain.AnalysisFilter
import com.ade.domain.AnalysisStart
import com.ade.domain.AnswerState
import com.ade.domain.DefaultAgentProblem
import com.ade.domain.Project
import com.ade.domain.ProjectId
import com.ade.domain.ProjectState
import com.ade.domain.WorkObstacle
import com.ade.domain.WorkReadiness

// 이슈 분석의 목록에 보여 줄 것. 화면은 여기의 글을 그대로 쓴다.
class AnalysisListPage(
    // 한 프로젝트의 것만 보고 있으면 있다.
    val project: AnalysisScope?,
    val undecidedOnly: Boolean,
    // 사람이 정할 것이 남은 분석의 수.
    val undecided: Int,
    val allHref: String,
    val undecidedHref: String,
    val analyses: List<AnalysisRow>,
    // 보여 줄 분석이 없으면 있다.
    val empty: EmptyAnalyses?,
    // 없으면 처음이거나 마지막 쪽이다.
    val previousHref: String?,
    val nextHref: String?,
) {
    companion object {
        fun of(board: AnalysisBoard, filter: AnalysisFilter, times: Times): AnalysisListPage {
            fun href(undecidedOnly: Boolean = filter.undecidedOnly, page: Int = 1): String = href(undecidedOnly, board.project?.id, page)
            return AnalysisListPage(
                project = board.project?.let { AnalysisScope(it.id.value, it.repository.name, "/ui/projects/${it.id.value}", href(filter.undecidedOnly, null)) },
                undecidedOnly = filter.undecidedOnly,
                undecided = board.undecided,
                allHref = href(undecidedOnly = false),
                undecidedHref = href(undecidedOnly = true),
                analyses = board.analyses.map { AnalysisRow.of(it, times) },
                empty = when {
                    board.analyses.isNotEmpty() -> null
                    board.start != null -> EmptyAnalyses.of(board.start, board.project)
                    filter.page > 0 && (!filter.undecidedOnly || board.undecided > 0) -> EmptyAnalyses("이 페이지에는 분석이 없습니다.", link = StepLink("첫 페이지", href()))
                    else -> EmptyAnalyses("정할 것이 남은 분석이 없습니다.", link = if (board.hasAny) StepLink("전체 보기", href(undecidedOnly = false)) else null)
                },
                previousHref = if (filter.page > 0) href(page = filter.page) else null,
                nextHref = if (board.hasNext) href(page = filter.page + 2) else null,
            )
        }

        // page는 1부터 센다. project가 없으면 모든 프로젝트의 것이다.
        fun href(undecidedOnly: Boolean, project: ProjectId?, page: Int = 1): String =
            "/ui/analyses" + listOfNotNull("undecided=true".takeIf { undecidedOnly }, project?.let { "project=${it.value}" }, "page=$page".takeIf { page > 1 }).joinToString("&").let { if (it.isEmpty()) "" else "?$it" }
    }
}

// 목록을 거른 프로젝트.
class AnalysisScope(
    val id: String,
    val name: String,
    val href: String,
    // 모든 프로젝트의 것으로 넓힌다. 정할 것만 보던 것은 그대로다.
    val allHref: String,
)

// 왜 비었고 어디로 가면 되는지.
class EmptyAnalyses(
    val text: String,
    val detail: String? = null,
    val link: StepLink? = null,
    // 분석할 이슈를 고를 수 있는 프로젝트.
    val projects: List<StepLink> = emptyList(),
    // 이슈에 댓글을 써서 시작하는 법도 알린다.
    val byComment: Boolean = false,
) {
    companion object {
        private const val MAX_PROJECTS = 5

        fun of(start: AnalysisStart, project: Project?): EmptyAnalyses {
            val obstacle: WorkObstacle? = start.readiness.obstacle
            return when {
                start.projects == null -> ofLocal(start.readiness)
                start.projects.isEmpty() -> EmptyAnalyses("일을 맡길 프로젝트가 없습니다. 저장소를 가져오면 이슈를 골라 분석을 맡길 수 있습니다.", link = StepLink("저장소 가져오기", "/ui/projects/import"))
                // 프로젝트가 여럿이면 저마다 이유가 달라, 목록에서 보게 한다.
                obstacle == WorkObstacle.PROJECT_NOT_READY && start.projects.size > 1 ->
                    EmptyAnalyses("일을 맡는 프로젝트가 없어 맡길 수 없습니다. 프로젝트 화면에서 상태를 보고 시작합니다.", link = linkOf(obstacle, ProjectState.PAUSED, projectId = null))
                obstacle != null -> start.projects.first().let { EmptyAnalyses(messageOf(obstacle, it.state, "분석"), link = linkOf(obstacle, it.state, it.id)) }
                project != null -> EmptyAnalyses("아직 분석한 이슈가 없습니다. 분석할 이슈를 고릅니다.", defaultProblemOf(start.readiness), issuesOf(project, "이슈 보기"))
                else -> start.projects.filter { it.state == ProjectState.READY }.let { ready ->
                    EmptyAnalyses(
                        "아직 분석한 이슈가 없습니다. 프로젝트를 골라 분석할 이슈를 고릅니다.", link = if (ready.size > MAX_PROJECTS) StepLink("모든 프로젝트", "/ui/projects") else null,
                        projects = ready.take(MAX_PROJECTS).map { issuesOf(it, it.repository.name) },
                    )
                }
            }
        }

        private fun issuesOf(project: Project, label: String) = StepLink(label, "/ui/projects/${project.id.value}/issues")

        // 화면에서 분석을 맡길 수 없는 서버(ade.mode=local). 이슈의 댓글이나 API로 맡긴다.
        private fun ofLocal(readiness: WorkReadiness): EmptyAnalyses {
            if (readiness.obstacle != null) return EmptyAnalyses(messageOf(readiness.obstacle, ProjectState.READY, "분석"), link = linkOf(readiness.obstacle, ProjectState.READY, projectId = null))
            val problem: String = defaultProblemOf(readiness) ?: return EmptyAnalyses("아직 분석한 이슈가 없습니다.", byComment = true)
            return when (readiness.defaultProblem) {
                DefaultAgentProblem.NOT_REGISTERED -> EmptyAnalyses(problem, "그 이름으로 등록하거나, 서버의 설정(ade.default-analyst)에 등록한 이름을 적고 서버를 다시 켭니다.", StepLink("에이전트 추가", "/ui/agents/new"))
                DefaultAgentProblem.NO_RESOURCE -> EmptyAnalyses(problem, "서버의 설정(ade.resources)에 적고 서버를 다시 켭니다.", StepLink("에이전트 보기", "/ui/agents"))
                DefaultAgentProblem.RESOURCE_OVER -> EmptyAnalyses(problem, EXTEND_RESOURCE, StepLink("에이전트 보기", "/ui/agents"))
                else -> EmptyAnalyses(problem, "서버의 설정(ade.default-analyst)에 이름을 적고 서버를 다시 켭니다.", StepLink("에이전트 보기", "/ui/agents"))
            }
        }
    }
}

class AnalysisRow(
    val id: String,
    val repo: String,
    val issue: Int,
    val badge: Badge,
    // 요약이나 실패한 이유의 첫 줄.
    val line: String?,
    // 사람이 할 일. 예: 제안 3개 가운데 2개가 남음, 답할 질문 1개.
    val note: String?,
    val agent: String,
    val submitted: Moment,
) {
    companion object {
        fun of(entry: AnalysisEntry, times: Times): AnalysisRow = with(entry.analysis) {
            AnalysisRow(
                id = id.value,
                repo = repo,
                issue = issueNumber,
                badge = Badge.of(status, entry.proposals, entry.undecided, entry.answerState),
                line = (entry.summary ?: entry.failureReason)?.lineSequence()?.firstOrNull { it.isNotBlank() }?.trim(),
                note = when {
                    cancelRequested -> "취소 중"
                    entry.undecided > 0 -> "제안 ${entry.proposals}개 가운데 ${entry.undecided}개가 남음${if (entry.unanswered > 0) ", 답할 질문 ${entry.unanswered}개" else ""}"
                    entry.answerState == AnswerState.WAITING && entry.unanswered > 0 -> "답할 질문 ${entry.unanswered}개. 답하면 이어서 분석합니다."
                    entry.answerState == AnswerState.WAITING -> "답은 적었지만 아직 다시 분석하지 않았습니다."
                    else -> null
                },
                agent = agentName,
                submitted = times.moment(createdAt),
            )
        }
    }
}
