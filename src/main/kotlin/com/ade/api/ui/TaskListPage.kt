package com.ade.api.ui

import com.ade.domain.GitHubSite
import com.ade.domain.Mover
import com.ade.domain.TaskBoard
import com.ade.domain.TaskFilter
import com.ade.domain.TaskKind
import com.ade.domain.TaskStage
import com.ade.domain.TaskStatus
import com.ade.domain.TaskSummary
import org.springframework.web.util.UriComponentsBuilder

// 작업 현황 화면에 보여 줄 것. 화면은 여기의 글을 그대로 쓴다.
class TaskListPage(
    val repos: List<RepoRow>,
    // 고른 저장소. 없으면 모든 저장소다.
    val repo: String?,
    // 고른 단계. 저장소를 바꿔도 이어서 거른다.
    val stage: String?,
    val stages: List<StageTab>,
    val tasks: List<TaskRow>,
    // 없으면 처음이거나 마지막 쪽이다.
    val previousHref: String?,
    val nextHref: String?,
    // 모든 작업이 기다리는 이유. 없으면 저마다 다르다.
    val alert: String?,
) {
    companion object {
        fun of(board: TaskBoard, filter: TaskFilter, site: GitHubSite, times: Times): TaskListPage {
            val counts: Map<String, Map<TaskStage, Int>> = board.counts.groupBy { it.repo }.mapValues { (_, counts) -> counts.associate { it.stage to it.count } }
            fun count(repo: String?, stage: TaskStage?): Int =
                counts.filterKeys { repo == null || it == repo }.values.sumOf { stages -> if (stage == null) stages.values.sum() else stages[stage] ?: 0 }

            val total: Int = count(filter.repo, filter.stage)
            return TaskListPage(
                repos = board.repos.map { repo ->
                    RepoRow(repo, href(repo, null), repo == filter.repo, OPEN_STAGES.map { StageCell(it.key, it.label, it.tone, count(repo, it), href(repo, it)) })
                },
                repo = filter.repo,
                stage = filter.stage?.name,
                stages = (listOf(null) + TaskStage.entries).map { StageTab(it?.key ?: "all", it?.label ?: "전체", count(filter.repo, it), href(filter.repo, it), it == filter.stage) },
                tasks = board.tasks.map { TaskRow.of(it, site, times) },
                previousHref = if (filter.page > 0) href(filter.repo, filter.stage, filter.page) else null,
                nextHref = if ((filter.page + 1L) * TaskBoard.PAGE_SIZE < total) href(filter.repo, filter.stage, filter.page + 2) else null,
                alert = board.diskShortage?.let { messageOf(it) },
            )
        }

        // page는 1부터 센다.
        fun href(repo: String?, stage: TaskStage?, page: Int = 1): String = UriComponentsBuilder.fromPath("/ui/tasks").apply {
            repo?.let { queryParam("repo", "{repo}") }
            stage?.let { queryParam("stage", it.name) }
            if (page > 1) queryParam("page", page)
        }.encode().buildAndExpand(mapOf("repo" to repo)).toUriString()

        // 저장소마다 보여 줄 단계. 끝난 것은 할 일이 없어 뺀다.
        private val OPEN_STAGES: List<TaskStage> = TaskStage.entries - TaskStage.ENDED
    }
}

// page는 1부터 센다. 돌아온 사이에 목록이 줄어 그 쪽이 없으면 첫 쪽을 보여 준다. 빈 쪽을 보이면 해당하는 작업이 하나도 없는 것으로 읽힌다.
fun <T> readShownPage(page: Int, isEmpty: (T) -> Boolean, read: (Int) -> T): T {
    val index: Int = maxOf(page, 1) - 1
    return read(index).let { if (index > 0 && isEmpty(it)) read(0) else it }
}

class RepoRow(
    val name: String,
    val href: String,
    val selected: Boolean,
    val cells: List<StageCell>,
)

class StageCell(
    // 화면의 id에 쓴다.
    val key: String,
    val label: String,
    val tone: String,
    val count: Int,
    val href: String,
)

class StageTab(
    val key: String,
    val label: String,
    val count: Int,
    val href: String,
    val selected: Boolean,
)

class TaskRow(
    val id: String,
    val repo: String,
    // 프로젝트의 것이 아니면 없다.
    val projectId: String?,
    val issue: Int,
    // 이슈의 제목. 모르면 없다.
    val title: String?,
    val scope: String?,
    // 지시의 첫 줄. 없으면 이슈 전체를 지시 없이 맡겼다.
    val instruction: String?,
    // 정하지 않았으면 서버의 기본 에이전트가 맡고, 밖에서 연 PR이면 맡을 에이전트가 없다.
    val agent: String,
    val badge: Badge,
    // 누구 차례인지. 끝난 작업이면 없다.
    val who: String?,
    // 사람이 해야 나아가는지. 목록에서 눈에 띄게 한다.
    val isMine: Boolean,
    // 상태에 덧붙일 말. 예: 취소 중. 기다리는 작업이면 그 이유다.
    val note: String?,
    val pullRequest: PullRequestLink?,
    val updated: Moment,
) {
    companion object {
        fun of(summary: TaskSummary, site: GitHubSite, times: Times, showsTitle: Boolean = true): TaskRow = with(summary.task) {
            TaskRow(
                id = id.value,
                repo = repo,
                projectId = projectId?.value,
                issue = issueNumber,
                title = summary.title.takeIf { showsTitle },
                scope = shownScope,
                instruction = instruction?.lineSequence()?.firstOrNull { it.isNotBlank() }?.trim(),
                agent = agentName ?: if (kind == TaskKind.REVIEW) "리뷰만" else "기본 에이전트",
                badge = Badge.of(this, summary.pullRequest?.state),
                who = summary.turn.turn.who,
                isMine = summary.turn.turn.mover == Mover.PERSON,
                note = noteOf(summary),
                pullRequest = summary.pullRequest?.let { PullRequestLink.of(it, repo, site) },
                updated = times.moment(updatedAt),
            )
        }

        private fun noteOf(summary: TaskSummary): String? = with(summary.task) {
            listOfNotNull(
                blockingOf(summary.turn.blocking),
                "취소 중".takeIf { cancelRequested },
                "PR 후속 작업".takeIf { fixNumber > 0 && (status == TaskStatus.QUEUED || status == TaskStatus.RUNNING || status == TaskStatus.ASKED) },
                if (status == TaskStatus.FAILED) failureReason?.lineSequence()?.firstOrNull() else waitOf(summary),
            ).joinToString(" · ").ifEmpty { null }
        }
    }
}
