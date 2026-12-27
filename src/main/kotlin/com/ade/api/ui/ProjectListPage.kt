package com.ade.api.ui

import com.ade.domain.ProjectState
import com.ade.domain.ProjectSummary
import com.ade.domain.TaskStage

// 프로젝트의 목록에 보여 줄 것. 화면은 여기의 글을 그대로 쓴다.
class ProjectListPage(
    val projects: List<ProjectCard>,
    // 보관한 것. 따로 아래에 둔다.
    val archived: List<ProjectCard>,
    // 설정 파일로 쓰던 때의 기록이 남아 있는지.
    val hasOldRecords: Boolean,
) {
    companion object {
        fun of(summaries: List<ProjectSummary>, hasOldRecords: Boolean): ProjectListPage {
            val (archived: List<ProjectSummary>, projects: List<ProjectSummary>) = summaries.partition { it.project.state == ProjectState.ARCHIVED }
            return ProjectListPage(projects.map { ProjectCard.of(it) }, archived.map { ProjectCard.of(it) }, hasOldRecords)
        }
    }
}

class ProjectCard(
    val id: String,
    val name: String,
    val href: String,
    // 공개나 비공개.
    val visibility: String,
    val badge: Badge,
    // 사람이 할 일이나 막힌 이유.
    val note: String?,
    val cells: List<StageCell>,
) {
    companion object {
        fun of(summary: ProjectSummary): ProjectCard = with(summary.project) {
            ProjectCard(
                id.value, repository.name, "/ui/projects/${id.value}", repository.visibility, state.badge,
                note = when (state) {
                    ProjectState.DRAFT -> "설정을 확인해야 일을 맡습니다."
                    ProjectState.BLOCKED -> blockedReason
                    else -> null
                },
                cells = cellsOf(summary),
            )
        }

        // 단계마다의 수와, 고를 제안이 남은 분석의 수. 누르면 그 목록이 열린다.
        fun cellsOf(summary: ProjectSummary): List<StageCell> {
            val base = "/ui/projects/${summary.project.id.value}"
            val stages: List<StageCell> = (TaskStage.entries - TaskStage.ENDED).map {
                val href: String = if (it == TaskStage.REVIEW) "$base/pulls" else ProjectTasksPage.href(summary.project.id.value, it)
                StageCell(it.label, it.tone, summary.counts[it] ?: 0, href)
            }
            return stages + StageCell("고를 제안", "warning", summary.undecided, "$base#undecided")
        }
    }
}
