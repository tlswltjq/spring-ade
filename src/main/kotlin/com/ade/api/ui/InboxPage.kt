package com.ade.api.ui

import com.ade.domain.GitHubSite
import com.ade.domain.Inbox
import com.ade.domain.InboxQuestion
import com.ade.domain.InquiryId
import com.ade.domain.NoChange
import com.ade.domain.ProjectId
import com.ade.domain.ProjectStop
import com.ade.domain.PullRequestState
import com.ade.domain.StoppedProject
import com.ade.domain.TaskSummary
import com.ade.domain.Turn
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
        const val COMPARE = "compare"

        // marks는 프로젝트의 id마다의 이름과 색이다. 프로젝트가 없는 서버면 비어 있고 저장소의 이름만 보여 준다.
        fun of(inbox: Inbox, marks: Map<String, ProjectMark>, site: GitHubSite, times: Times): InboxPage {
            fun placeOf(projectId: ProjectId?, repo: String) = Place(projectId?.let { marks[it.value] }, repo)
            val stopped: List<InboxRow> = inbox.projects.mapNotNull { project -> marks[project.projectId.value]?.let { projectRow(project, it, times) } } +
                inbox.tasks.map { taskRow(it, placeOf(it.task.projectId, it.task.repo), site, times) }
            // 한 작업이 여럿을 물었으면 맨 앞의 것에만 작업의 id를 준다.
            val firsts: Set<InquiryId> = inbox.questions.distinctBy { it.task?.task?.id }.map { it.inquiry.id }.toSet()
            return InboxPage(
                inbox.questions.map { QuestionItem.of(it, it.inquiry.id in firsts, placeOf(it.inquiry.repository.projectId, it.inquiry.repository.name), site, times) },
                inbox.counts.questions,
                listOf(
                    InboxGroup("proposals", "분석", inbox.counts.undecided, inbox.undecided.map { analysisRow(it, placeOf(it.projectId, it.entry.analysis.repo), times) }),
                    InboxGroup("stopped", "멈춘 일", inbox.counts.projects + inbox.counts.tasks, stopped.sortedBy { it.at }),
                    InboxGroup("pulls", "PR", inbox.counts.reviews, inbox.reviews.map { reviewRow(it, placeOf(it.task.projectId, it.task.repo), site, times) }),
                ).filter { it.rows.isNotEmpty() },
            )
        }

        private fun analysisRow(undecided: UndecidedAnalysis, place: Place, times: Times): InboxRow {
            val row: AnalysisRow = AnalysisRow.of(undecided.entry, times)
            val href = "/ui/analyses/${row.id}"
            // 제안 없이 질문만 낸 분석이다. 답을 모두 적어 두었으면 다시 분석하기만 하면 된다.
            val actions: List<InboxAction> = if (undecided.entry.answerState == null) listOf(InboxAction.open("review", "제안 검토", href)) else listOf(
                InboxAction.open("answer", if (undecided.entry.unanswered > 0) "답변" else "다시 분석", href), InboxAction.post("dismiss", "그만두기", "$href/dismiss"),
            )
            return InboxRow(
                row.id, askOf(undecided.entry), "#${row.issue}", undecided.title, scope = null, href, row.line, row.note, place, listOf(row.badge),
                undecided.changedAt, times.since(if (undecided.entry.answerState == null) "제안한 지" else "질문한 지", undecided.changedAt), actions,
            )
        }

        private fun projectRow(project: StoppedProject, mark: ProjectMark, times: Times): InboxRow {
            val id: String = project.projectId.value
            val (badge: Badge, href: String, action: InboxAction) = when (project.stop) {
                ProjectStop.BLOCKED -> Triple(Badge("접근 불가", "critical"), mark.href, InboxAction.post("recheck", "다시 확인", "${mark.href}/recheck"))
                ProjectStop.AUTO_MERGE_HALTED -> "${mark.href}/auto-merge".let { Triple(Badge("자동 병합 멈춤", "warning"), it, InboxAction.open("auto-merge", "자동 병합 보기", it)) }
            }
            return InboxRow(
                "$id-${project.stop.name.lowercase()}", askOf(project.stop), number = null, mark.name, scope = null, href, line = null, plain(project.reason), Place(mark, mark.fullName), listOf(badge),
                project.since, times.since("멈춘 지", project.since), listOf(action),
            )
        }

        private fun taskRow(summary: TaskSummary, place: Place, site: GitHubSite, times: Times): InboxRow {
            val base = "/ui/tasks/${summary.task.id.value}"
            // 다시 맡길 것이 없다. 등록하면 저절로 시작한다.
            if (summary.turn.turn == Turn.AGENT) {
                return rowOf(
                    summary, place, site, times, badges = { listOf(Badge("에이전트 없음", "warning")) },
                    note = { row -> listOfNotNull(summary.missingAgent?.let { messageOf(it) }, row.note).joinToString(" ").ifEmpty { null } },
                    listOf(InboxAction.open("agent", "에이전트 추가", "/ui/agents/new"), InboxAction.post("cancel", "취소", "$base/cancel")),
                )
            }
            val closed: PullRequestLink? = summary.pullRequest?.takeIf { it.state == PullRequestState.CLOSED }?.let { PullRequestLink.of(it, summary.task.repo, site) }
            return rowOf(
                summary, place, site, times, badges = { listOf(if (summary.turn.turn == Turn.CONFIRM) Badge("확인 필요", "warning") else it.badge) },
                note = { row -> listOfNotNull(summary.task.noChange?.takeIf { summary.turn.turn == Turn.CONFIRM }?.let { NoChange.describe(it.result) }, row.note).joinToString(" ").ifEmpty { null } },
                listOfNotNull(
                    if (summary.turn.turn == Turn.CONFIRM) InboxAction.open("confirm", "확인", base) else if (closed == null) InboxAction.post("retry", "다시 시도", "$base/retry").takeIf { summary.turn.writable } else InboxAction("pr", "PR #${closed.number} 보기", closed.href, sends = false, external = true),
                    // 같은 일을 새로 맡기면 기다리던 작업이 새 작업을 기다린다(TaskSequencer.follow).
                    reassignOf(summary.task)?.takeIf { closed != null && summary.turn.writable }?.let { InboxAction.open("reassign", "새로 맡기기", it) },
                    InboxAction.post("dismiss", "그만두기", "$base/dismiss").takeIf { summary.turn.turn == Turn.RETRY },
                    summary.turn.blocking.takeIf { it > 0 }?.let { InboxAction.post("cancel-blocked", cancelBlockedOf(it), "$base/cancel-blocked") },
                ),
            )
        }

        private fun reviewRow(summary: TaskSummary, place: Place, site: GitHubSite, times: Times): InboxRow {
            val pullRequest: PullRequestDetail = PullRequestDetail.of(checkNotNull(summary.pullRequest), summary.autoMerge, summary.task, summary.turn.turn, site, times)
            // 이미 병합했으니 검토가 아니라 기준 branch를 고치는 일이다.
            if (summary.turn.turn == Turn.BROKEN) {
                return rowOf(
                    summary, place, site, times, badges = { listOfNotNull(pullRequest.link.base) },
                    note = { "이 PR을 병합한 뒤 ${summary.task.baseBranch}의 CI가 실패했습니다. 다시 통과하면 여기에서 사라집니다." },
                    listOf(InboxAction("pr", "PR #${pullRequest.link.number} 보기", pullRequest.link.href, sends = false, external = true)),
                )
            }
            return rowOf(
                summary, place, site, times,
                badges = { listOfNotNull(pullRequest.link.ci, pullRequest.link.conflict).ifEmpty { listOf(pullRequest.badge) } },
                note = { listOfNotNull(pullRequest.autoMerge, pullRequest.conflict).joinToString(" ").ifEmpty { null } },
                listOfNotNull(
                    // 양쪽을 보고 정한 뒤 PR에서 한다.
                    ConflictPage.hrefOf(summary.task, summary.pullRequest)?.let { InboxAction.open(COMPARE, "충돌 비교", it) },
                    InboxAction("pr", "PR #${pullRequest.link.number} 검토", pullRequest.link.href, sends = false, external = true),
                ),
            )
        }

        private fun rowOf(summary: TaskSummary, place: Place, site: GitHubSite, times: Times, badges: (TaskRow) -> List<Badge>, note: (TaskRow) -> String?, actions: List<InboxAction>): InboxRow {
            val row: TaskRow = TaskRow.of(summary, site, times)
            return InboxRow(
                row.id, askOf(summary), "#${row.issue}", row.title, row.scope, "/ui/tasks/${row.id}", row.instruction, note(row), place, badges(row), summary.since, times.since(sinceOf(summary), summary.since), actions,
            )
        }

        // 이유에는 GitHub의 댓글에 쓰는 표시(`)가 있다.
        private fun plain(reason: String?): String? = reason?.replace("`", "")
    }
}

// 물은 것과 답하는 칸.
class QuestionItem(
    // 화면의 id. 작업의 상세에서 돌아올 줄을 찾게 작업의 id를 쓴다(ReturnLink).
    val id: String,
    val card: InquiryCard,
    val place: Place,
    // 예: #12
    val issue: String?,
    val title: String?,
    // 물은 때. 늘어놓을 때만 쓴다.
    val askedAt: Instant,
) {
    companion object {
        fun of(question: InboxQuestion, isFirst: Boolean, place: Place, site: GitHubSite, times: Times) =
            QuestionItem(question.task?.task?.id?.value?.takeIf { isFirst } ?: "inquiry-${question.inquiry.id.value}-task", InquiryCard.of(question.inquiry, InboxPage.PATH, site, times), place, (question.task?.task?.issueNumber ?: question.inquiry.issueNumber)?.let { "#$it" }, question.task?.title, question.inquiry.askedAt)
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
    // 무엇을 해야 하는지. 첫 화면에 보인다.
    val ask: String,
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
    // 기다리기 시작한 때. 늘어놓을 때만 쓴다.
    val at: Instant,
    // 예: 실패한 지 3분.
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
