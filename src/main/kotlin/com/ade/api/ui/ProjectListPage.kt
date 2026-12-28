package com.ade.api.ui

import com.ade.domain.GitHubSite
import com.ade.domain.Goal
import com.ade.domain.GoalStatus
import com.ade.domain.OngoingStages
import com.ade.domain.OngoingWork
import com.ade.domain.OutsideReview
import com.ade.domain.ProjectActivity
import com.ade.domain.ProjectId
import com.ade.domain.ProjectState
import com.ade.domain.ProjectSummary
import com.ade.domain.Turn

// 프로젝트의 목록에 보여 줄 것. 화면은 여기의 글을 그대로 쓴다.
class ProjectListPage(
    val ongoing: OngoingTasks,
    val projects: List<ProjectCard>,
    // 보관한 것. 따로 아래에 둔다.
    val archived: List<ProjectCard>,
    // 설정 파일로 쓰던 때의 기록이 남아 있는지.
    val hasOldRecords: Boolean,
) {
    companion object {
        fun of(summaries: List<ProjectSummary>, work: OngoingWork, goals: List<Goal>, hasOldRecords: Boolean, site: GitHubSite, times: Times): ProjectListPage {
            val marks: Map<ProjectId, ProjectMark> = ProjectMark.of(summaries.map { it.project })
            val (archived: List<ProjectSummary>, projects: List<ProjectSummary>) = summaries.partition { it.project.state == ProjectState.ARCHIVED }
            // 사람의 답을 기다리는 것부터 하나만 보여 준다. 보관한 프로젝트의 Goal은 움직이지 않는다.
            val shown: Map<ProjectId, Goal> = goals.sortedByDescending { it.status != GoalStatus.ACTIVE }.distinctBy { it.projectId }.associateBy { it.projectId }
            fun cardOf(summary: ProjectSummary) = ProjectCard.of(summary, work.activities.getValue(summary.project.id), shown[summary.project.id]?.takeIf { summary.project.state != ProjectState.ARCHIVED }, marks.getValue(summary.project.id).hue, times)
            return ProjectListPage(OngoingTasks.of(summaries, work, site, times), projects.map { cardOf(it) }, archived.map { cardOf(it) }, hasOldRecords)
        }
    }
}

class ProjectCard(
    val id: String,
    val name: String,
    val href: String,
    // 작업의 줄과 같은 색(ProjectMark).
    val hue: Int,
    // 공개나 비공개.
    val visibility: String,
    val badge: Badge,
    // 사람이 할 일이나 막힌 이유.
    val note: String?,
    // 하고 있는 Goal. 없으면 없다.
    val goal: GoalLink?,
    val todoCount: Int,
    // 할 일을 종류마다 센 것. 모두 더하면 todoCount다.
    val reasons: List<TodoReason>,
    val workingCount: Int,
    val waitingCount: Int,
    // 맡긴 일이 마지막으로 바뀐 때. 맡긴 일이 없으면 없다.
    val last: Moment?,
    // 자동 병합이 어떤지. 일을 맡지 않는 프로젝트면 없다.
    val autoMerge: String?,
) {
    // 할 일도 끝나지 않은 작업도 없다.
    val idle: Boolean get() = todoCount + workingCount + waitingCount == 0

    companion object {
        fun of(summary: ProjectSummary, activity: ProjectActivity, goal: Goal?, hue: Int, times: Times): ProjectCard = with(summary.project) {
            ProjectCard(
                id.value, repository.name, "/ui/projects/${id.value}", hue, repository.visibility, state.badge,
                note = when (state) {
                    ProjectState.DRAFT -> "설정을 확인해야 일을 맡습니다."
                    ProjectState.BLOCKED -> blockedReason
                    else -> null
                },
                goal = goal?.let { GoalLink.of(it) },
                todoCount = activity.counts.total,
                reasons = reasonsOf(activity.counts).map { (label, count) -> TodoReason("$label $count", if (label == ANALYSES) AnalysisListPage.href(undecidedOnly = true, id) else null) },
                workingCount = activity.counts.working,
                waitingCount = activity.counts.waiting,
                last = activity.lastAt?.let { times.moment(it) },
                autoMerge = if (state == ProjectState.READY || state == ProjectState.PAUSED) autoMergeOf(activity) else null,
            )
        }

        // 프로젝트 전체가 멈춘 것과 PR 하나를 사람에게 넘긴 것을 나눠 말한다.
        private fun autoMergeOf(activity: ProjectActivity): String {
            fun count(vararg turns: Turn): Int = turns.sumOf { activity.counts.turns[it] ?: 0 }
            val handed: Int = count(Turn.HELD, Turn.CONFLICT, Turn.CI, Turn.UNREAD)
            val mergesOutside: Boolean = activity.autoMerge.outside == OutsideReview.MERGE
            return when {
                activity.autoMerge.haltedReason != null -> "자동 병합 멈춤"
                !activity.autoMerge.enabled && !mergesOutside -> "자동 병합 꺼짐"
                count(Turn.BASE) > 0 -> "자동 병합 멈춤 · 기준 브랜치의 CI 실패"
                else -> (if (activity.autoMerge.enabled) "자동 병합 켜짐" else "밖에서 연 PR만 자동 병합") + if (handed > 0) " · PR ${handed}건은 직접 확인" else ""
            }
        }

        fun undecidedCell(count: Int, href: String) = StageCell("undecided", "제안 검토", "warning", count, href)

        // 사람이 정할 것이 남은 분석의 수와, 단계마다의 수. 누르면 그 목록이 열린다.
        fun cellsOf(summary: ProjectSummary): List<StageCell> {
            val base = "/ui/projects/${summary.project.id.value}"
            val stages: List<StageCell> = OngoingStages.ORDER.map {
                StageCell(it.key, it.label, it.tone, summary.counts[it] ?: 0, ProjectTasksPage.href(summary.project.id.value, it))
            }
            return listOf(undecidedCell(summary.undecided, "$base#undecided")) + stages
        }
    }
}

class TodoReason(
    // 예: 충돌 1
    val label: String,
    // 그것만 모은 화면. 없으면 없다.
    val href: String?,
)
