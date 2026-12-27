package com.ade.api.ui

import com.ade.domain.GitHubSite
import com.ade.domain.Inbox
import com.ade.domain.OngoingWork
import com.ade.domain.Project
import com.ade.domain.ProjectId
import com.ade.domain.ProjectState
import com.ade.domain.ProjectSummary
import com.ade.domain.TaskStage
import java.time.Instant

// 첫 화면의 위쪽. 보는 사람의 할 일과, ADE가 하고 있거나 기다리는 작업.
class OngoingTasks(
    // 메뉴의 수(LayoutInfo)와 같다.
    val todoCount: Int,
    val workingCount: Int,
    val waitingCount: Int,
    // 오래 기다린 것부터 몇 개.
    val todos: List<Todo>,
    // 할 일이 아닌 끝나지 않은 작업. 하고 있는 것부터다.
    val tasks: List<OngoingTask>,
    // 상태마다의 작업. 누르면 그 목록이 열린다.
    val stages: List<StageCell>,
    // 할 일도 작업도 없을 때 할 것. 모두 보관했으면 없다.
    val start: StartStep?,
) {
    val isIdle: Boolean get() = todoCount + workingCount + waitingCount == 0

    val hasMoreTodos: Boolean get() = todoCount > todos.size

    companion object {
        fun of(summaries: List<ProjectSummary>, work: OngoingWork, site: GitHubSite, times: Times): OngoingTasks {
            val marks: Map<ProjectId, ProjectMark> = ProjectMark.of(summaries.map { it.project })
            val counted: List<ProjectSummary> = summaries.filter { it.project.state != ProjectState.ARCHIVED }
            return OngoingTasks(
                todoCount = work.inbox.counts.total,
                workingCount = work.inbox.counts.working,
                waitingCount = work.inbox.counts.waiting,
                todos = Todo.allOf(work.inbox, marks, site, times),
                tasks = work.inbox.others.mapNotNull { summary -> marks[summary.task.projectId]?.let { OngoingTask(it, TaskRow.of(summary, site, times)) } },
                stages = TaskStage.entries.map { stage -> StageCell(stage.key, stage.label, stage.tone, counted.sumOf { it.counts[stage] ?: 0 }, TaskListPage.href(null, stage)) }.filter { it.count > 0 },
                start = work.start?.let { StartStep(marks.getValue(it.project.id), it.project.version, ProjectOverviewPage.startOf(it)) },
            )
        }
    }
}

// 맡긴 일이 하나도 없을 때 다음에 할 것.
class StartStep(
    val project: ProjectMark,
    // 프로젝트를 바꾸는 버튼이 함께 보낸다.
    val version: Int,
    val step: NextStep,
)

// 할 일 하나를 무엇을 해야 하는지로 적은 줄.
class Todo(
    // 작업의 할 일이면 작업의 id다. 작업의 상세에서 이 줄로 돌아온다(ReturnLink).
    val id: String,
    // 예: 충돌을 어떻게 풀지 정해 주세요
    val ask: String,
    // 그것을 할 화면. 충돌한 PR이면 양쪽을 비교한 화면이다.
    val href: String,
    // 이슈의 번호와 제목. 프로젝트의 일이면 없다.
    val number: String?,
    val title: String?,
    val scope: String?,
    val project: ProjectMark?,
    val since: Moment,
) {
    companion object {
        fun allOf(inbox: Inbox, marks: Map<ProjectId, ProjectMark>, site: GitHubSite, times: Times): List<Todo> {
            val page: InboxPage = InboxPage.of(inbox, marks.mapKeys { it.key.value }, site, times)
            val questions: List<Pair<Instant, Todo>> = page.questions.map { item ->
                with(item) { askedAt to Todo(id, ANSWER, card.taskHref ?: card.goalHref ?: InboxPage.PATH, issue, title ?: card.question, scope = null, place.mark, times.since("질문한 지", askedAt)) }
            }
            val rows: List<Pair<Instant, Todo>> = page.groups.flatMap { it.rows }.map { it.at to Todo(it.id, it.ask, it.actions.find { action -> action.key == InboxPage.COMPARE }?.href ?: it.href, it.number, it.title.takeIf { _ -> it.number != null }, it.scope, it.place.mark, it.since) }
            return (questions + rows).sortedBy { it.first }.take(OngoingWork.MAX_TODOS).map { it.second }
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
