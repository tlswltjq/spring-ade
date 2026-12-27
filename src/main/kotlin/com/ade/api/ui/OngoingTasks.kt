package com.ade.api.ui

import com.ade.domain.GitHubSite
import com.ade.domain.OngoingStages
import com.ade.domain.OngoingWork
import com.ade.domain.Project
import com.ade.domain.ProjectId
import com.ade.domain.ProjectState
import com.ade.domain.ProjectSummary
import com.ade.domain.TaskStage
import com.ade.domain.UndecidedAnalysis

// 첫 화면에 보여 줄 모든 프로젝트의 끝나지 않은 일.
class OngoingTasks(
    // 정할 분석과 단계마다의 수. 누르면 그 목록이 열린다.
    val cells: List<StageCell>,
    // 사람이 답해야 다음으로 가는 것. 맨 위에 보여 준다.
    val decisions: List<Decision>,
    val tasks: List<OngoingTask>,
    // 한 단계에서 보여 줄 수보다 많아 여기에 다 보이지 않는지.
    val hasMore: Boolean,
) {
    val isEmpty: Boolean get() = decisions.isEmpty() && tasks.isEmpty()

    companion object {
        fun of(summaries: List<ProjectSummary>, work: OngoingWork, site: GitHubSite, times: Times): OngoingTasks {
            val marks: Map<ProjectId, ProjectMark> = ProjectMark.of(summaries.map { it.project })
            // 작업을 읽을 때와 같은 프로젝트의 것만 센다(ProjectWorkReader.readOngoing).
            val counted: List<ProjectSummary> = summaries.filter { it.project.state != ProjectState.ARCHIVED }
            val undecided: StageCell = ProjectCard.undecidedCell(counted.sumOf { it.undecided }, "/ui/analyses?undecided=true")
            val cells: List<StageCell> = listOf(undecided) + OngoingStages.ORDER.map { stage ->
                StageCell(stage.key, stage.label, stage.tone, counted.sumOf { it.counts[stage] ?: 0 }, TaskListPage.href(null, stage))
            }
            return OngoingTasks(
                cells,
                work.undecided.mapNotNull { analysis -> marks[analysis.projectId]?.let { Decision.of(it, analysis, times) } },
                work.tasks.mapNotNull { summary -> marks[summary.task.projectId]?.let { OngoingTask(it, TaskRow.of(summary, site, times), summary.stage == TaskStage.QUESTION) } },
                hasMore = cells.any { it.count > OngoingStages.MAX_TASKS },
            )
        }
    }
}

// 사람이 정할 것이 남은 분석 하나.
class Decision(
    val project: ProjectMark,
    // 이슈의 제목. 모르면 없다.
    val title: String?,
    val analysis: AnalysisRow,
    val updated: Moment,
) {
    companion object {
        fun of(project: ProjectMark, analysis: UndecidedAnalysis, times: Times) = Decision(project, analysis.title, AnalysisRow.of(analysis.entry, times), times.moment(analysis.changedAt))
    }
}

class OngoingTask(
    val project: ProjectMark,
    val task: TaskRow,
    // 사람의 답을 기다린다.
    val waitsForAnswer: Boolean,
)

// 여러 프로젝트를 함께 보여 줄 때 구분하는 이름과 색. 색은 이름과 늘 함께 쓴다.
class ProjectMark(
    // 저장소의 이름. 이름이 같은 다른 저장소가 있으면 앞에 주인도 적는다.
    val name: String,
    val fullName: String,
    val href: String,
    // 색의 번호(style.css의 hue-0부터). 등록한 차례대로 돌려 쓴다.
    val hue: Int,
) {
    companion object {
        private const val HUES = 8

        // projects는 보관한 것까지 등록한 차례여야 한다. 그래야 다른 프로젝트가 늘거나 보관돼도 색이 그대로다.
        fun of(projects: List<Project>): Map<ProjectId, ProjectMark> {
            fun shortName(project: Project): String = project.repository.name.substringAfter('/')
            val shared: Set<String> = projects.groupingBy { shortName(it) }.eachCount().filterValues { it > 1 }.keys
            return projects.withIndex().associate { (index, project) ->
                val short: String = shortName(project)
                val full: String = project.repository.name
                project.id to ProjectMark(if (short in shared) full else short, full, "/ui/projects/${project.id.value}", index % HUES)
            }
        }
    }
}
