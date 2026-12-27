package com.ade.api.ui

import com.ade.domain.GitHubSite
import com.ade.domain.Goal
import com.ade.domain.GoalStatus
import com.ade.domain.OngoingStages
import com.ade.domain.OngoingWork
import com.ade.domain.ProjectId
import com.ade.domain.ProjectState
import com.ade.domain.ProjectSummary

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
            fun cardOf(summary: ProjectSummary) = ProjectCard.of(summary, shown[summary.project.id]?.takeIf { summary.project.state != ProjectState.ARCHIVED }, marks.getValue(summary.project.id).hue)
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
    // Public이나 Private.
    val visibility: String,
    val badge: Badge,
    // 사람이 할 일이나 막힌 이유.
    val note: String?,
    // 하고 있는 Goal. 없으면 없다.
    val goal: GoalLink?,
    val cells: List<StageCell>,
) {
    // 끝나지 않은 작업도, 정할 제안도 없다.
    val idle: Boolean get() = cells.all { it.count == 0 }

    companion object {
        fun of(summary: ProjectSummary, goal: Goal?, hue: Int): ProjectCard = with(summary.project) {
            ProjectCard(
                id.value, repository.name, "/ui/projects/${id.value}", hue, repository.visibility, state.badge,
                note = when (state) {
                    ProjectState.DRAFT -> "설정을 확인해야 일을 맡습니다."
                    ProjectState.BLOCKED -> blockedReason
                    else -> null
                },
                goal = goal?.let { GoalLink.of(it) },
                cells = cellsOf(summary),
            )
        }

        fun undecidedCell(count: Int, href: String) = StageCell("undecided", "Needs decision", "warning", count, href)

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
