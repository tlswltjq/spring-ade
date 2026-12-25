package com.ade.api.ui

import com.ade.domain.CiStatus
import com.ade.domain.PullRequest
import com.ade.domain.PullRequestState
import com.ade.domain.Task
import com.ade.domain.TaskBoard
import com.ade.domain.TaskFilter
import com.ade.domain.TaskStage
import com.ade.domain.TaskStatus
import com.ade.domain.TaskSummary
import org.springframework.web.util.UriComponentsBuilder

// 작업 현황 화면에 보여 줄 것. 화면은 여기의 글을 그대로 쓴다.
class TaskListPage(
    val repos: List<RepoRow>,
    // 고른 저장소. 없으면 모든 저장소다.
    val repo: String?,
    val stages: List<StageTab>,
    val tasks: List<TaskRow>,
    // 없으면 처음이거나 마지막 쪽이다.
    val previousHref: String?,
    val nextHref: String?,
) {
    companion object {
        fun of(board: TaskBoard, filter: TaskFilter, times: Times): TaskListPage {
            val counts: Map<String, Map<TaskStage, Int>> = board.counts.groupBy { it.repo }.mapValues { (_, counts) -> counts.associate { it.stage to it.count } }
            fun count(repo: String?, stage: TaskStage?): Int =
                counts.filterKeys { repo == null || it == repo }.values.sumOf { stages -> if (stage == null) stages.values.sum() else stages[stage] ?: 0 }

            val total: Int = count(filter.repo, filter.stage)
            return TaskListPage(
                repos = board.repos.map { repo ->
                    RepoRow(repo, href(repo, null), repo == filter.repo, OPEN_STAGES.map { StageCell(it.label, it.tone, count(repo, it), href(repo, it)) })
                },
                repo = filter.repo,
                stages = (listOf(null) + TaskStage.entries).map { StageTab(it?.label ?: "전체", count(filter.repo, it), href(filter.repo, it), it == filter.stage) },
                tasks = board.tasks.map { TaskRow.of(it, times) },
                previousHref = if (filter.page > 0) href(filter.repo, filter.stage, filter.page) else null,
                nextHref = if ((filter.page + 1L) * TaskBoard.PAGE_SIZE < total) href(filter.repo, filter.stage, filter.page + 2) else null,
            )
        }

        // page는 1부터 센다.
        private fun href(repo: String?, stage: TaskStage?, page: Int = 1): String = UriComponentsBuilder.fromPath("/ui/tasks").apply {
            repo?.let { queryParam("repo", "{repo}") }
            stage?.let { queryParam("stage", it.name) }
            if (page > 1) queryParam("page", page)
        }.encode().buildAndExpand(mapOf("repo" to repo)).toUriString()

        // 저장소마다 보여 줄 단계. 끝난 것은 할 일이 없어 뺀다.
        private val OPEN_STAGES: List<TaskStage> = TaskStage.entries - TaskStage.ENDED
    }
}

class RepoRow(
    val name: String,
    val href: String,
    val selected: Boolean,
    val cells: List<StageCell>,
)

class StageCell(
    val label: String,
    val tone: String,
    val count: Int,
    val href: String,
)

class StageTab(
    val label: String,
    val count: Int,
    val href: String,
    val selected: Boolean,
)

class TaskRow(
    val id: String,
    val repo: String,
    val issue: Int,
    val scope: String?,
    // 지시의 첫 줄. 없으면 이슈 전체를 지시 없이 맡겼다.
    val instruction: String?,
    val agent: String?,
    val badge: Badge,
    // 상태에 덧붙일 말. 예: 취소하는 중.
    val note: String?,
    val pullRequest: PullRequestLink?,
    val updated: Moment,
) {
    companion object {
        fun of(summary: TaskSummary, times: Times): TaskRow = with(summary.task) {
            TaskRow(
                id = id.value,
                repo = repo,
                issue = issueNumber,
                scope = scope,
                instruction = instruction?.lineSequence()?.firstOrNull { it.isNotBlank() }?.trim(),
                agent = agentName,
                badge = Badge.of(this, summary.stage, summary.pullRequest),
                note = noteOf(this, summary.blocked),
                pullRequest = summary.pullRequest?.let { PullRequestLink.of(it, repo) },
                updated = times.moment(updatedAt),
            )
        }

        private fun noteOf(task: Task, blocked: Boolean): String? = when {
            task.cancelRequested -> "취소하는 중"
            blocked -> "앞의 작업을 기다림"
            task.status == TaskStatus.FAILED -> task.failureReason?.lineSequence()?.firstOrNull()
            (task.status == TaskStatus.QUEUED || task.status == TaskStatus.RUNNING) && task.fixNumber > 0 -> "PR 고치기"
            else -> null
        }
    }
}

// 상태를 한 낱말로 보여 준다. tone은 색이다(style.css). 색만으로 구분하지 않게 늘 글을 함께 둔다.
class Badge(
    val label: String,
    val tone: String,
) {
    companion object {
        fun of(task: Task, stage: TaskStage, pullRequest: PullRequest?): Badge = when {
            stage != TaskStage.ENDED -> Badge(stage.label, stage.tone)
            pullRequest?.state == PullRequestState.MERGED && task.status == TaskStatus.PR_OPENED -> Badge("병합됨", "good")
            task.status == TaskStatus.PR_OPENED -> Badge("PR 닫힘", "plain")
            task.status == TaskStatus.NO_CHANGES -> Badge("바꿀 것 없음", "plain")
            else -> Badge("취소됨", "plain")
        }
    }
}

class PullRequestLink(
    val number: Int,
    val href: String,
    // 열려 있는 PR의 CI. 아직 없으면 없다.
    val ci: Badge?,
) {
    companion object {
        fun of(pullRequest: PullRequest, repo: String) = PullRequestLink(
            number = pullRequest.number,
            href = "https://github.com/$repo/pull/${pullRequest.number}",
            ci = pullRequest.ciStatus?.takeIf { pullRequest.state == PullRequestState.OPEN }?.let {
                when (it) {
                    CiStatus.RUNNING -> Badge("CI 도는 중", "running")
                    CiStatus.PASSED -> Badge("CI 통과", "good")
                    CiStatus.FAILED -> Badge("CI 실패", "critical")
                    CiStatus.STOPPED -> Badge("CI 멈춤", "warning")
                }
            },
        )
    }
}

val TaskStage.label: String
    get() = when (this) {
        TaskStage.WAITING -> "대기"
        TaskStage.RUNNING -> "실행 중"
        TaskStage.REVIEW -> "검토할 PR"
        TaskStage.FAILED -> "실패"
        TaskStage.ENDED -> "끝남"
    }

val TaskStage.tone: String
    get() = when (this) {
        TaskStage.WAITING, TaskStage.ENDED -> "plain"
        TaskStage.RUNNING -> "running"
        TaskStage.REVIEW -> "warning"
        TaskStage.FAILED -> "critical"
    }
