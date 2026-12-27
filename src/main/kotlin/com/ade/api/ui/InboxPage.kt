package com.ade.api.ui

import com.ade.domain.GitHubSite
import com.ade.domain.Inbox
import com.ade.domain.InboxQuestion
import com.ade.domain.ProjectId
import com.ade.domain.ProjectStop
import com.ade.domain.StoppedProject
import com.ade.domain.TaskStatus
import com.ade.domain.TaskSummary
import com.ade.domain.UndecidedAnalysis
import java.time.Instant

// 사람이 해야 다음으로 가는 것을 모은 화면. 답이 없으면 agent가 멈춰 있는 것부터 묶어서 보여 준다.
class InboxPage(
    val questions: List<QuestionItem>,
    // 보이지 않는 것까지 센 질문의 수.
    val questionCount: Int,
    // 하나도 없는 묶음은 나오지 않는다.
    val groups: List<InboxGroup>,
) {
    val hasMoreQuestions: Boolean get() = questionCount > questions.size

    val isEmpty: Boolean get() = questions.isEmpty() && groups.isEmpty()

    companion object {
        const val PATH = "/ui/inbox"

        // marks는 프로젝트의 id마다의 이름과 색이다. 프로젝트가 없는 서버면 비어 있고 저장소의 이름만 보여 준다.
        fun of(inbox: Inbox, marks: Map<String, ProjectMark>, site: GitHubSite, times: Times): InboxPage {
            fun placeOf(projectId: ProjectId?, repo: String) = Place(projectId?.let { marks[it.value] }, repo)
            val stopped: List<Pair<Instant, InboxRow>> = inbox.projects.mapNotNull { project -> marks[project.projectId.value]?.let { project.since to projectRow(project, it, times) } } +
                inbox.tasks.map { it.task.updatedAt to taskRow(it, placeOf(it.task.projectId, it.task.repo), site, times) }
            return InboxPage(
                inbox.questions.map { QuestionItem.of(it, placeOf(it.inquiry.repository.projectId, it.inquiry.repository.name), site, times) },
                inbox.counts.questions,
                listOf(
                    InboxGroup("proposals", "분석", inbox.counts.undecided, inbox.undecided.map { analysisRow(it, placeOf(it.projectId, it.entry.analysis.repo), times) }),
                    InboxGroup("stopped", "Stopped", inbox.counts.projects + inbox.counts.tasks, stopped.sortedBy { it.first }.map { it.second }),
                    InboxGroup("pulls", "Pull requests", inbox.counts.reviews, inbox.reviews.map { reviewRow(it, placeOf(it.task.projectId, it.task.repo), site, times) }),
                ).filter { it.rows.isNotEmpty() },
            )
        }

        private fun analysisRow(undecided: UndecidedAnalysis, place: Place, times: Times): InboxRow {
            val row: AnalysisRow = AnalysisRow.of(undecided.entry, times)
            val href = "/ui/analyses/${row.id}"
            // 제안 없이 질문만 낸 분석이다. 답을 모두 적어 두었으면 다시 분석하기만 하면 된다.
            val actions: List<InboxAction> = if (undecided.entry.answerState == null) listOf(InboxAction.open("review", "Review", href)) else listOf(
                InboxAction.open("answer", if (undecided.entry.unanswered > 0) "답변" else "다시 분석", href), InboxAction.post("dismiss", "그만두기", "$href/dismiss"),
            )
            return InboxRow(
                row.id, "#${row.issue}", undecided.title, scope = null, href, row.line, row.note, place, listOf(row.badge), times.moment(undecided.changedAt), actions,
            )
        }

        private fun projectRow(project: StoppedProject, mark: ProjectMark, times: Times): InboxRow {
            val id: String = project.projectId.value
            val (badge: Badge, href: String, action: InboxAction) = when (project.stop) {
                ProjectStop.BLOCKED -> Triple(Badge("Blocked", "critical"), mark.href, InboxAction.post("recheck", "Recheck access", "${mark.href}/recheck"))
                ProjectStop.AUTO_MERGE_HALTED -> "${mark.href}/auto-merge".let { Triple(Badge("Auto-merge off", "warning"), it, InboxAction.open("auto-merge", "Review", it)) }
            }
            return InboxRow("$id-${project.stop.name.lowercase()}", number = null, mark.name, scope = null, href, line = null, plain(project.reason), Place(mark, mark.fullName), listOf(badge), times.moment(project.since), listOf(action))
        }

        private fun taskRow(summary: TaskSummary, place: Place, site: GitHubSite, times: Times): InboxRow {
            val base = "/ui/tasks/${summary.task.id.value}"
            // 앞의 작업이 멈춰 시작하지 못하는 것은 아직 기다리는 작업이다.
            val failed: Boolean = summary.task.status == TaskStatus.FAILED
            return rowOf(
                summary, place, site, times, times.moment(summary.task.updatedAt),
                badges = { row -> listOf(if (failed) row.badge else Badge("Stuck", "warning")) },
                note = { if (failed) it.note else summary.blocker?.let { blocker -> "${stopReasonOf(blocker)}. 그대로 두면 시작하지 않습니다." } },
                if (failed) listOf(InboxAction.post("retry", "Retry", "$base/retry"), InboxAction.post("dismiss", "Dismiss", "$base/dismiss")) else listOf(InboxAction.post("cancel", "Cancel", "$base/cancel")),
            )
        }

        private fun reviewRow(summary: TaskSummary, place: Place, site: GitHubSite, times: Times): InboxRow {
            val pullRequest: PullRequestDetail = PullRequestDetail.of(checkNotNull(summary.pullRequest), summary.autoMerge, summary.task, site, times)
            // 병합한 PR이 여기 있으면 그 뒤 기준 branch의 CI가 실패한 것이다.
            pullRequest.link.base?.let { base ->
                return rowOf(
                    summary, place, site, times, times.moment(summary.pullRequest.endedAt ?: summary.task.updatedAt), badges = { listOf(base) },
                    note = { "이 PR을 병합한 뒤 ${summary.task.baseBranch}의 CI가 실패했습니다. 다시 통과하면 여기에서 사라집니다." },
                    listOf(InboxAction("pr", "View PR #${pullRequest.link.number}", pullRequest.link.href, sends = false, external = true)),
                )
            }
            return rowOf(
                summary, place, site, times, times.moment(summary.pullRequest.openedAt),
                badges = { listOfNotNull(pullRequest.link.ci, pullRequest.link.conflict).ifEmpty { listOf(pullRequest.badge) } },
                note = { listOfNotNull(pullRequest.autoMerge, pullRequest.conflict).joinToString(" ").ifEmpty { null } },
                listOf(InboxAction("pr", "Review PR #${pullRequest.link.number}", pullRequest.link.href, sends = false, external = true)),
            )
        }

        private fun rowOf(summary: TaskSummary, place: Place, site: GitHubSite, times: Times, since: Moment, badges: (TaskRow) -> List<Badge>, note: (TaskRow) -> String?, actions: List<InboxAction>): InboxRow {
            val row: TaskRow = TaskRow.of(summary, site, times)
            return InboxRow(row.id, "#${row.issue}", row.title, row.scope, "/ui/tasks/${row.id}", row.instruction, note(row), place, badges(row), since, actions)
        }

        // 이유에는 GitHub의 댓글에 쓰는 표시(`)가 있다.
        private fun plain(reason: String?): String? = reason?.replace("`", "")
    }
}

// 물은 것과 답하는 칸.
class QuestionItem(
    val card: InquiryCard,
    val place: Place,
    // 예: #12
    val issue: String?,
    val title: String?,
) {
    companion object {
        fun of(question: InboxQuestion, place: Place, site: GitHubSite, times: Times) =
            QuestionItem(InquiryCard.of(question.inquiry, InboxPage.PATH, site, times), place, (question.task?.task?.issueNumber ?: question.inquiry.issueNumber)?.let { "#$it" }, question.task?.title)
    }
}

class InboxGroup(
    // 화면의 id다.
    val key: String,
    val label: String,
    // 보이지 않는 것까지 센 수.
    val count: Int,
    val rows: List<InboxRow>,
) {
    val hasMore: Boolean get() = count > rows.size
}

class InboxRow(
    val id: String,
    // 이슈의 번호. 프로젝트의 줄이면 없다.
    val number: String?,
    val title: String?,
    val scope: String?,
    val href: String,
    // 무엇을 하는 일인지.
    val line: String?,
    // 왜 기다리는지.
    val note: String?,
    val place: Place,
    val badges: List<Badge>,
    val since: Moment,
    val actions: List<InboxAction>,
)

// 어느 프로젝트의 것인지. 프로젝트가 아니면 저장소의 이름만 있다.
class Place(
    val mark: ProjectMark?,
    val repo: String,
)

class InboxAction(
    // 줄의 id와 함께 화면의 id가 된다.
    val key: String,
    val label: String,
    val href: String,
    // 바꾸는 일이라 POST로 보내는지. 아니면 그 화면을 연다.
    val sends: Boolean,
    // GitHub에서 여는지.
    val external: Boolean = false,
) {
    companion object {
        fun open(key: String, label: String, href: String) = InboxAction(key, label, href, sends = false)

        fun post(key: String, label: String, href: String) = InboxAction(key, label, href, sends = true)
    }
}
