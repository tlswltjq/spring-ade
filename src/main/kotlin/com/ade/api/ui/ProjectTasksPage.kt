package com.ade.api.ui

import com.ade.domain.GitHubSite
import com.ade.domain.ProjectTasks
import com.ade.domain.PullRequest
import com.ade.domain.TaskStage
import com.ade.domain.TaskSummary

// 프로젝트의 작업 목록에 보여 줄 것.
class ProjectTasksPage(
    val head: ProjectHead,
    val stages: List<StageTab>,
    val table: ProjectTaskTable,
    // 없으면 처음이거나 마지막 쪽이다.
    val previousHref: String?,
    val nextHref: String?,
) {
    companion object {
        fun of(found: ProjectTasks, site: GitHubSite, times: Times): ProjectTasksPage {
            val id: String = found.summary.project.id.value
            val counts: Map<TaskStage, Int> = found.summary.counts
            return ProjectTasksPage(
                head = ProjectHead.of(found.summary.project, ProjectSection.TASKS, site),
                stages = (listOf(null) + TaskStage.entries).map { StageTab(it?.key ?: "all", it?.label ?: "All", if (it == null) counts.values.sum() else counts[it] ?: 0, href(id, it), it == found.stage) },
                table = ProjectTaskTable(found.summary.project.repository.name, found.tasks.map { TaskRow.of(it, site, times) }),
                previousHref = if (found.page > 0) href(id, found.stage, found.page) else null,
                nextHref = if (found.hasNext) href(id, found.stage, found.page + 2) else null,
            )
        }

        // page는 1부터 센다.
        fun href(id: String, stage: TaskStage?, page: Int = 1): String =
            "/ui/projects/$id/tasks" + listOfNotNull(stage?.let { "stage=$it" }, "page=$page".takeIf { page > 1 }).joinToString("&").let { if (it.isEmpty()) "" else "?$it" }
    }
}

// 프로젝트의 작업이 연 PR의 목록에 보여 줄 것.
class ProjectPullRequestsPage(
    val head: ProjectHead,
    val pullRequests: List<PullRequestRow>,
    val previousHref: String?,
    val nextHref: String?,
) {
    companion object {
        fun of(found: ProjectTasks, site: GitHubSite, times: Times): ProjectPullRequestsPage {
            val base = "/ui/projects/${found.summary.project.id.value}/pulls"
            return ProjectPullRequestsPage(
                head = ProjectHead.of(found.summary.project, ProjectSection.PULL_REQUESTS, site),
                pullRequests = found.tasks.mapNotNull { summary -> summary.pullRequest?.let { PullRequestRow.of(summary, it, site, times) } },
                previousHref = if (found.page > 0) "$base${if (found.page > 1) "?page=${found.page}" else ""}" else null,
                nextHref = if (found.hasNext) "$base?page=${found.page + 2}" else null,
            )
        }
    }
}

class PullRequestRow(
    val taskId: String,
    val issue: Int,
    // 이슈의 제목. 모르면 없다.
    val title: String?,
    val scope: String?,
    val pullRequest: PullRequestDetail,
    // 작업의 상태. PR의 상태와 같은 말이면 없다. 예: PR을 고치려고 기다린다.
    val task: Badge?,
    val opened: Moment,
) {
    companion object {
        fun of(summary: TaskSummary, pullRequest: PullRequest, site: GitHubSite, times: Times) = with(summary.task) {
            PullRequestRow(
                id.value, issueNumber, summary.title, scope, PullRequestDetail.of(pullRequest, summary.autoMerge, this, summary.turn.turn, site, times),
                task = Badge.of(status, pullRequest.state).takeIf { summary.stage != TaskStage.REVIEW && summary.stage != TaskStage.ENDED }, times.moment(pullRequest.openedAt),
            )
        }
    }
}
