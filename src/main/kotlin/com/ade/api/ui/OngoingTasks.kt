package com.ade.api.ui

import com.ade.domain.GitHubSite
import com.ade.domain.OngoingStages
import com.ade.domain.Project
import com.ade.domain.ProjectId
import com.ade.domain.ProjectState
import com.ade.domain.ProjectSummary
import com.ade.domain.TaskStage
import com.ade.domain.TaskSummary

// 첫 화면에 보여 줄 모든 프로젝트의 끝나지 않은 작업.
class OngoingTasks(
    // 단계마다의 수. 누르면 작업 화면이 그 단계로 열린다.
    val cells: List<StageCell>,
    val tasks: List<OngoingTask>,
    // 한 단계에서 보여 줄 수보다 많아 여기에 다 보이지 않는지.
    val hasMore: Boolean,
) {
    companion object {
        fun of(summaries: List<ProjectSummary>, tasks: List<TaskSummary>, site: GitHubSite, times: Times): OngoingTasks {
            val marks: Map<ProjectId, ProjectMark> = ProjectMark.of(summaries.map { it.project })
            // 작업을 읽을 때와 같은 프로젝트의 것만 센다(ProjectWorkReader.readOngoing).
            val counted: List<ProjectSummary> = summaries.filter { it.project.state != ProjectState.ARCHIVED }
            val cells: List<StageCell> = OngoingStages.ORDER.map { stage ->
                StageCell(stage.key, stage.label, stage.tone, counted.sumOf { it.counts[stage] ?: 0 }, TaskListPage.href(null, stage))
            }
            return OngoingTasks(
                cells,
                tasks.mapNotNull { summary -> marks[summary.task.projectId]?.let { OngoingTask(it, TaskRow.of(summary, site, times)) } },
                hasMore = cells.any { it.count > OngoingStages.MAX_TASKS },
            )
        }
    }
}

class OngoingTask(
    val project: ProjectMark,
    val task: TaskRow,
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
