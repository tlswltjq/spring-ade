package com.ade.api.ui

import com.ade.domain.AfterMerge
import com.ade.domain.AttemptRecord
import com.ade.domain.AttemptStatus
import com.ade.domain.AutoMergeState
import com.ade.domain.AutoMergeStatus
import com.ade.domain.BaseCi
import com.ade.domain.CiStatus
import com.ade.domain.DiskShortage
import com.ade.domain.FiledIssue
import com.ade.domain.FiledIssueStatus
import com.ade.domain.FixCause
import com.ade.domain.FixResult
import com.ade.domain.GitHubSite
import com.ade.domain.GoalHold
import com.ade.domain.Inquiry
import com.ade.domain.InquiryStatus
import com.ade.domain.MissingAgent
import com.ade.domain.ModelUsage
import com.ade.domain.NoChangeResult
import com.ade.domain.PriorTask
import com.ade.domain.ProjectHold
import com.ade.domain.PullRequest
import com.ade.domain.PullRequestState
import com.ade.domain.PullRequestWriter
import com.ade.domain.QuotaUsage
import com.ade.domain.Task
import com.ade.domain.TaskDetail
import com.ade.domain.TaskFix
import com.ade.domain.TaskKind
import com.ade.domain.TaskStatus
import com.ade.domain.TaskWait
import com.ade.domain.Turn
import java.math.BigDecimal
import java.math.RoundingMode

// 작업 상세 화면에 보여 줄 것. 화면은 여기의 글을 그대로 쓴다.
class TaskDetailPage(
    val id: String,
    val repo: String,
    // 프로젝트 개요. 프로젝트가 없으면 그 저장소로 거른 작업 목록이다.
    val repoHref: String,
    // 이 작업을 연 목록.
    val back: ReturnLink,
    // 이 화면의 주소. 버튼을 누른 뒤 여기로 돌아온다.
    val href: String,
    val issue: Int,
    // 밖에서 연 PR이면 없다.
    val issueHref: String?,
    // 이슈의 제목. 모르면 없다.
    val title: String?,
    val scope: String?,
    // 이 작업이 속한 Goal의 화면. 사람이 따로 맡긴 작업이면 없다.
    val goalHref: String?,
    val badge: Badge,
    // 누구 차례인지. 끝난 작업이면 없다.
    val turn: Badge?,
    val now: NowDetail,
    // 지금 도는 agent가 마지막으로 한 일. 없으면 없다.
    val activity: ActivityLine?,
    // 서버가 지금 실행하는 검증. 없으면 없다.
    val check: CheckLine?,
    // 충돌한 PR에서 양쪽을 비교한 화면. 충돌하지 않았으면 없다.
    val compareHref: String?,
    // 이 작업이 멈춰 시작하지 못하는 작업을 한꺼번에 취소하는 버튼의 이름. 그런 작업이 없으면 없다.
    val cancelBlocked: String?,
    // 다시 맡길 수 있을 때만 있다.
    val retry: RetryDetail?,
    val steps: List<StepDetail>,
    // 취소를 받아 멈추는 중이다.
    val canceling: Boolean,
    val cancelable: Boolean,
    val retryable: Boolean,
    val dismissible: Boolean,
    val failureReason: String?,
    // 기다리는 작업일 때만 있다. 앞의 작업을 기다리면 waitsFor에, 아니면 이유가 waits에 있다.
    val waits: List<String>,
    val waitsFor: List<PriorTaskLink>,
    // 앞의 작업이 멈춰 시작할 수 없으면 있다. 멈춘 것마다 하나다.
    val stops: List<StopDetail>,
    // 바꾼 것 없이 끝났으면 서버가 어디까지 확인했는지. 확인하기 전에 끝난 작업이면 없다.
    val noChange: NoChangePanel?,
    val instruction: String?,
    val agent: String?,
    val baseBranch: String,
    val submitted: Moment,
    val updated: Moment,
    val pullRequest: PullRequestDetail?,
    // 결과를 왜 믿을 수 있는지. 확인할 결과가 없으면 없다.
    val evidence: TaskEvidence?,
    // 답할 질문. 물은 차례다.
    val questions: List<InquiryCard>,
    // 답했거나 답하지 않아도 되는 질문. 새 것부터다.
    val pastQuestions: List<InquiryCard>,
    // 모든 시도에서 쓴 것. 아직 쓴 것을 모르면 없다.
    val total: UsageTotal?,
    // 연 PR을 고친 일. 아직 시작하지 않은 것도 있다. 새 것부터다.
    val fixes: List<FixDetail>,
    // 새 것부터다.
    val attempts: List<AttemptDetail>,
    // 이 작업에서 발견해 이슈로 등록하는 문제.
    val findings: List<FindingRow>,
) {
    // 앞의 작업이 멈춘 그 작업이면 stops에서 한 번만 말한다.
    val shownPriors: List<PriorTaskLink> get() = waitsFor.filter { prior -> stops.none { it.id == prior.id } }

    companion object {
        // back은 이 작업을 연 화면이다. 모르면 없다. hasProjects는 프로젝트의 화면이 있는 서버인지다(ade.mode=app).
        fun of(detail: TaskDetail, site: GitHubSite, times: Times, back: ReturnLink?, hasProjects: Boolean): TaskDetailPage = with(detail.history.task) {
            val href: String = back?.detailOf(id.value) ?: "/ui/tasks/${id.value}"
            val projectHref: String? = projectId?.takeIf { hasProjects }?.let { "/ui/projects/${it.value}" }
            val pullRequest: PullRequestDetail? = detail.pullRequest?.let { PullRequestDetail.of(it, detail.autoMerge, this, detail.turn.turn, site, times, detail.hold) }
            val (open: List<Inquiry>, past: List<Inquiry>) = detail.history.inquiries.sortedBy { it.id.value }.partition { it.status == InquiryStatus.OPEN }
            // 옮기지 않은 기록은 볼 수만 있다(RecordAccess).
            val changeable: Boolean = detail.hold != ProjectHold.NOT_MIGRATED
            val waits: Boolean = status == TaskStatus.QUEUED && detail.end == null
            // PR이 끝났으면 다시 맡겨도 고치지 않는다(FixGuard).
            val retryable: Boolean = (status == TaskStatus.FAILED || status == TaskStatus.CANCELED) && detail.end == null && detail.hold?.isWritable != false && !detail.isPlanOver
            fun cardOf(inquiry: Inquiry): InquiryCard = InquiryCard.of(inquiry, href, site, times)
            TaskDetailPage(
                id = id.value,
                repo = repo,
                repoHref = projectHref ?: TaskListPage.href(repo, null),
                back = back ?: ReturnLink.default(this, projectHref),
                href = href,
                issue = issueNumber,
                issueHref = if (kind == TaskKind.REVIEW) null else site.issue(repo, issueNumber),
                title = detail.title,
                scope = shownScope,
                goalHref = goalId?.let { goal -> projectId?.let { GoalLink.href(it, goal) } },
                badge = Badge.of(this, detail.end ?: detail.pullRequest?.state),
                turn = badgeOf(detail.turn.turn),
                now = NowDetail.of(detail, pullRequest, site),
                activity = detail.activity?.let { ActivityLine.of(it, times) },
                check = detail.check?.let { CheckLine.of(it, times) },
                compareHref = ConflictPage.hrefOf(this, detail.pullRequest)?.let { back?.addTo(it) ?: it },
                cancelBlocked = detail.turn.blocking.takeIf { it > 0 && changeable }?.let { cancelBlockedOf(it) },
                retry = if (retryable) RetryDetail.of(detail, site) else null,
                steps = StepDetail.allOf(detail, pullRequest, times),
                canceling = cancelRequested,
                cancelable = cancelable && changeable,
                retryable = retryable,
                dismissible = status == TaskStatus.FAILED && changeable,
                failureReason = failureReason,
                waits = if (waits) waitsOf(detail.wait, times) else emptyList(),
                waitsFor = detail.wait?.after.orEmpty().filter { waits }.map { PriorTaskLink.of(it) },
                stops = detail.wait?.stoppedBy.orEmpty().filter { detail.turn.turn == Turn.STUCK }.map { StopDetail.of(it) },
                noChange = noChange?.let { NoChangePanel.of(this, it, detail.turn.blocking, detail.hold, times) },
                instruction = instruction,
                agent = agentName ?: "없음. 이 PR을 리뷰만 합니다.".takeIf { kind == TaskKind.REVIEW },
                baseBranch = baseBranch,
                submitted = times.moment(createdAt),
                updated = times.moment(updatedAt),
                pullRequest = pullRequest,
                evidence = TaskEvidence.of(detail, site, times),
                questions = if (changeable) open.map { cardOf(it) } else emptyList(),
                pastQuestions = past.reversed().map { cardOf(it) },
                total = UsageTotal.of(detail.history.attempts),
                fixes = detail.fixes.sortedByDescending { it.number }.map { FixDetail.of(it, this, times) },
                attempts = detail.history.attempts.reversed().mapIndexed { index, attempt ->
                    AttemptDetail.of(attempt, detail.fixes.find { it.number == attempt.fixNumber }, this, asked = detail.history.inquiries.any { it.attemptId == attempt.id }, latest = index == 0, times)
                },
                findings = detail.findings.map { FindingRow.of(it, repo, site) },
            )
        }
    }
}

// 작업에서 발견한 문제 하나.
class FindingRow(
    val id: String,
    val title: String,
    val badge: Badge,
    // 등록한 이슈나 이미 있던 이슈. 아직 없으면 없다.
    val number: Int?,
    val href: String?,
    val note: String?,
) {
    companion object {
        fun of(issue: FiledIssue, repo: String, site: GitHubSite): FindingRow {
            val (badge: Badge, note: String?) = when (issue.status) {
                FiledIssueStatus.PENDING -> Badge("등록 대기", "warning") to issue.reason
                FiledIssueStatus.FILED -> Badge("이슈로 등록함", "good") to null
                FiledIssueStatus.DUPLICATE -> Badge("이미 있음", "plain") to "같은 이슈가 있어 새로 등록하지 않았습니다."
                FiledIssueStatus.REFUSED -> Badge("등록 실패", "critical") to issue.reason
            }
            return FindingRow(issue.id, issue.draft.title, badge, issue.number, issue.number?.let { site.issue(repo, it) }, note)
        }
    }
}

// 지금 하는(또는 마지막으로 한) 고치기. 이슈를 맡은 첫 일이면 없다.
private val TaskDetail.fix: TaskFix? get() = fixes.find { it.number == history.task.fixNumber }

// PR이 어떻게 끝났는지. 끝나지 않았으면 없다. 고치는 동안 사람이 병합하거나 닫을 수 있어 작업의 상태만으로는 알 수 없다.
// 서버가 병합한 PR은 GitHub에서 다시 읽기 전에도 병합된 것이다.
val TaskDetail.end: PullRequestState?
    get() = if (autoMerge?.status == AutoMergeStatus.MERGED) PullRequestState.MERGED else pullRequest?.state?.takeIf { it != PullRequestState.OPEN }

// 지금 필요한 것 하나. 화면의 맨 위에서 누구 차례인지(Turn), 어떤 상태고 무엇을 하면 되는지 말한다.
class NowDetail(
    val title: String,
    // 칸의 색. Badge와 같다.
    val tone: String,
    // 왜 그런지. 실패한 이유, 질문, 기다리는 이유는 TaskDetailPage에 따로 있다.
    val reasons: List<String> = emptyList(),
    // 무엇을 하면 되는지, 가만히 두면 어떻게 되는지.
    val next: String? = null,
    // 열어 볼 PR. 사람이 볼 차례가 아니면 없다.
    val review: PullRequestLink? = null,
    // 먼저 열어 볼 앞의 작업의 id.
    val prior: String? = null,
    // 같은 일을 새로 맡길 이슈의 화면. 이 작업을 다시 맡길 수 없는데 기다리는 작업이 있을 때만 있다.
    val reassign: String? = null,
) {
    companion object {
        fun of(detail: TaskDetail, pullRequest: PullRequestDetail?, site: GitHubSite): NowDetail {
            val task: Task = detail.history.task
            val cause: FixCause? = detail.fix?.cause
            if (task.kind == TaskKind.REVIEW) ofOutside(detail, pullRequest)?.let { return it }
            return when (detail.turn.turn) {
                Turn.ANSWER -> ofAsked(detail)
                Turn.RETRY -> ofFailed(detail, cause, pullRequest, "더 하지 않을 것이면 '그만두기'를 눌러 주세요.".takeIf { detail.hold != ProjectHold.NOT_MIGRATED })
                Turn.BLOCKS -> ofBlocking(detail, cause, pullRequest)
                Turn.CONFIRM -> ofUnchanged(detail, if (detail.turn.writable) "아래의 근거를 보고 맞으면 '완료로 처리'를 눌러 주세요. 아니면 ${if (task.scope == null) "이슈에 /ade로 다시 맡기거나 " else ""}기다리는 작업을 취소해 주세요." else "${detail.hold?.cause.orEmpty()} 지금은 완료로 처리할 수 없습니다. 기다리는 작업은 취소할 수 있습니다.")
                Turn.GOAL ->
                    if (task.status == TaskStatus.QUEUED) NowDetail("선행 작업이 멈췄습니다", "plain", next = "목표에서 해당 작업을 다시 진행하거나 목표 화면에서 확인을 요청합니다.", prior = detail.wait?.stoppedBy?.firstOrNull()?.task?.id?.value)
                    else ofFailed(detail, cause, pullRequest, "목표가 진행 중이면 누르지 않아도 자동으로 다시 진행하거나 목표 화면에서 확인을 요청합니다.")
                Turn.WORK -> when {
                    task.status == TaskStatus.PUSHED -> NowDetail("PR을 여는 중입니다", "running", next = "변경은 푸시했습니다.")
                    task.cancelRequested -> NowDetail("작업을 멈추고 있습니다", "plain", next = "하던 것이 멈추면 '취소됨'으로 끝납니다.")
                    else -> ofRunning(detail, cause)
                }
                Turn.AGENT -> NowDetail("시작하지 못하고 있습니다", "warning", next = "하지 않을 것이면 작업을 취소해 주세요.")
                Turn.QUEUE, Turn.AFTER, Turn.STUCK -> ofQueued(detail.wait, cause)
                Turn.LIMIT -> if (task.status == TaskStatus.QUEUED) ofQueued(detail.wait, cause) else ofPullRequest(detail, checkNotNull(pullRequest))
                Turn.CONFLICT, Turn.CI, Turn.BASE, Turn.HELD, Turn.UNREAD, Turn.AUTHOR, Turn.REVIEW, Turn.CHECK, Turn.MERGE -> ofPullRequest(detail, checkNotNull(pullRequest))
                Turn.PAUSED -> ofPaused(detail, cause, pullRequest)
                Turn.BROKEN, Turn.ENDED -> ofEnded(detail, cause, pullRequest, site)
            }
        }

        // 밖에서 연 PR은 판정하거나 병합까지 한다. 다른 작업과 같은 말이면 null이다.
        private fun ofOutside(detail: TaskDetail, pullRequest: PullRequestDetail?): NowDetail? {
            val reasons: List<String> = listOfNotNull(pullRequest?.autoMerge)
            return when (detail.turn.turn) {
                Turn.WORK -> NowDetail("PR을 리뷰하고 있습니다", "running", next = "끝나면 판정과 이유를 PR에 댓글로 답니다.").takeUnless { detail.history.task.cancelRequested }
                Turn.CHECK -> NowDetail("PR을 리뷰할 때를 기다립니다", "running", reasons, "지금 할 일은 없습니다.")
                Turn.AUTHOR -> NowDetail("PR을 올린 쪽을 기다립니다", "plain", reasons, "ADE는 이 PR의 코드를 고치지 않습니다. 지금 할 일은 없습니다.", pullRequest?.link)
                Turn.HELD -> NowDetail("이 PR을 어떻게 할지 정해 주세요", "review", reasons, "다시 보게 하려면 PR에 /ade로 시작하는 댓글을 써 주세요.", pullRequest?.link)
                Turn.ENDED -> NowDetail("이 프로젝트에서는 PR을 리뷰하지 않습니다", "plain", next = "맡기려면 프로젝트의 '자동 병합'에서 바꿔 주세요.").takeIf { detail.end == null }
                else -> null
            }
        }

        // PR이 끝났으면 고치기가 어떻게 됐든 할 일은 PR로 정해진다.
        private fun ofEnded(detail: TaskDetail, cause: FixCause?, pullRequest: PullRequestDetail?, site: GitHubSite): NowDetail {
            val task: Task = detail.history.task
            if (detail.end != null && pullRequest != null) return ofClosed(detail, pullRequest, site)
            return when (task.status) {
                TaskStatus.NO_CHANGES -> ofUnchanged(detail, "${if (task.kind == TaskKind.PLAN) "결과" else "이유"}는 마지막 실행의 '에이전트의 마지막 말'에 있습니다.".takeIf { detail.history.attempts.lastOrNull()?.finalResponse != null })
                TaskStatus.FAILED -> NowDetail(failureOf(task, cause), "plain", next = if (detail.isPlanOver) PLAN_OVER else if (task.goalId == null) "같은 일을 다른 작업이 맡아 더 할 것이 없습니다." else "목표가 끝났거나 이 이슈를 빼 더 할 것이 없습니다.")
                TaskStatus.CANCELED -> if (detail.isPlanOver) NowDetail("취소한 작업입니다", "plain", next = PLAN_OVER) else NowDetail("취소한 작업입니다", "plain", next = retryOf(detail.hold))
                else -> NowDetail("PR을 열었습니다", "review")
            }
        }

        // 바꾼 것 없이 끝났다. 서버가 확인하지 못한 것을 끝난 일처럼 말하지 않는다. 어디까지 확인했는지는 NoChangePanel에 있다.
        private fun ofUnchanged(detail: TaskDetail, next: String?): NowDetail {
            val task: Task = detail.history.task
            val title: String = if (task.kind == TaskKind.PLAN) "목표에 남은 일을 살펴보고 끝났습니다" else when (task.noChange?.result) {
                NoChangeResult.UNCONFIRMED -> "코드 변경 없이 끝났지만, 정말 변경할 내용이 없는지 확인하지 못했습니다"
                NoChangeResult.UNCHECKED -> "이미 구현되어 있다고 판단해 PR 없이 끝났습니다"
                NoChangeResult.EXPLAINED -> "코드 변경 없이 답변만 작성하고 끝났습니다"
                NoChangeResult.CONFIRMED, NoChangeResult.ACCEPTED, null -> "변경할 내용이 없어 PR 없이 끝났습니다"
            }
            return NowDetail(title, if (detail.turn.turn == Turn.CONFIRM || task.noChange?.result == NoChangeResult.UNCONFIRMED) "warning" else "plain", next = next)
        }

        private fun ofClosed(detail: TaskDetail, pullRequest: PullRequestDetail, site: GitHubSite): NowDetail {
            val reasons: List<String> = listOfNotNull(pullRequest.autoMerge)
            val state: AutoMergeState? = detail.autoMerge
            val baseCi: BaseCi? = detail.pullRequest?.baseCi
            if (baseCi?.status == AfterMerge.FAILED) {
                val revert: PullRequestLink? = state?.revertUrl?.substringAfterLast('/')?.toIntOrNull()?.let { PullRequestLink(it, site.pullRequest(detail.history.task.repo, it), ci = null, conflict = null) }
                return when {
                    baseCi.isRecovered -> NowDetail("PR이 병합되어 끝났습니다", "good", reasons, "병합한 뒤 기준 브랜치의 CI가 실패했지만 그사이 다시 통과했습니다.")
                    revert != null -> NowDetail("병합한 뒤 CI가 실패했습니다", "critical", reasons, "롤백 PR을 생성했습니다. 롤백하려면 해당 PR을 병합하고, 그렇지 않으면 기준 브랜치를 수정해 주세요.", revert)
                    else -> NowDetail("병합한 뒤 CI가 실패했습니다", "critical", reasons + listOfNotNull(state?.revertFailure?.let { "롤백 PR은 생성하지 않았습니다. ${it.replace("`", "")}" }), "기준 브랜치를 수정하거나 병합한 변경 사항을 롤백해 주세요.")
                }
            }
            val next: String? = when (detail.history.task.status) {
                TaskStatus.QUEUED, TaskStatus.RUNNING, TaskStatus.PUSHED -> "PR이 끝났으므로 하던 고치기는 곧 그만둡니다."
                TaskStatus.ASKED -> "남은 질문에는 답하지 않아도 됩니다."
                TaskStatus.FAILED -> "그 전에 하던 고치기는 실패했지만 더 할 일은 없습니다."
                else -> null
            }
            return if (detail.end == PullRequestState.MERGED) NowDetail("PR이 병합되어 끝났습니다", "good", reasons, next) else NowDetail("PR을 병합하지 않고 닫았습니다", "plain", reasons, next)
        }

        private fun failureOf(task: Task, cause: FixCause?): String = when (cause) {
            null -> if (task.kind == TaskKind.PLAN) "목표를 이슈로 나누지 못했습니다" else "작업이 실패했습니다"
            is FixCause.CiFailure -> "PR의 CI 실패를 수정하지 못했습니다"
            is FixCause.ReviewRequest -> "PR에서 요청한 작업을 완료하지 못했습니다"
            is FixCause.MergeReview -> "병합 전 리뷰를 완료하지 못했습니다"
            is FixCause.Findings -> "리뷰 지적 사항을 수정하지 못했습니다"
            is FixCause.Conflict -> "PR의 충돌을 풀지 못했습니다"
        }

        private fun ofFailed(detail: TaskDetail, cause: FixCause?, pullRequest: PullRequestDetail?, giveUp: String?): NowDetail =
            ofStopped(detail, failureOf(detail.history.task, cause), "critical", pullRequest, giveUp)

        // 이 작업이 풀려야 뒤의 작업이 시작한다.
        private fun ofBlocking(detail: TaskDetail, cause: FixCause?, pullRequest: PullRequestDetail?): NowDetail {
            val task: Task = detail.history.task
            if (pullRequest != null) {
                val reassign: String? = reassignOf(task).takeIf { detail.turn.writable }
                return NowDetail(
                    "PR을 닫아 기다리는 작업이 멈췄습니다", "warning", listOfNotNull(blockingOf(detail.turn.blocking)?.plus(".")),
                    "PR을 다시 열어 병합하면 이어서 시작합니다. 병합하지 않을 것이면 ${if (reassign == null) "" else "같은 일을 새로 맡기거나 "}기다리는 작업을 취소해 주세요.", pullRequest.link, reassign = reassign,
                )
            }
            return ofStopped(detail, if (task.status == TaskStatus.FAILED) failureOf(task, cause) else "취소한 작업을 기다리는 작업이 있습니다", "warning", null, "더 하지 않을 것이면 기다리는 작업을 취소해 주세요.")
        }

        private fun retryOf(hold: ProjectHold?): String = when {
            hold == null -> "'다시 시도'를 누르면 다시 맡깁니다."
            hold.isWritable -> "${hold.cause} '다시 시도'를 눌러도 다시 시작할 때까지 기다립니다."
            else -> "${hold.cause} 지금은 다시 맡길 수 없습니다."
        }

        // 실패했거나 취소했다. 다시 맡길 수 있는지는 프로젝트에 달려 있다. PR이 열려 있으면 사람이 끝낼 수도 있다.
        private fun ofStopped(detail: TaskDetail, title: String, tone: String, pullRequest: PullRequestDetail?, giveUp: String?) = NowDetail(
            title, tone, listOfNotNull(blockingOf(detail.turn.blocking)?.plus("."), pullRequest?.conflict),
            listOfNotNull(retryOf(detail.hold), pullRequest?.let { if (it.conflict == null) "PR은 열려 있으니 직접 고치거나 병합해도 됩니다." else "PR은 열려 있으니 직접 고쳐도 됩니다." }, giveUp).joinToString(" "), pullRequest?.link,
        )

        // 답하는 칸은 이 아래에 있다.
        private fun ofAsked(detail: TaskDetail): NowDetail {
            val open: Int = detail.history.inquiries.count { it.status == InquiryStatus.OPEN }
            return NowDetail(
                if (open > 1) "질문 ${open}개에 답해 주세요" else "질문에 답해 주세요", "warning",
                next = detail.hold?.let { "${it.cause} 답해도 ${if (it == ProjectHold.PAUSED) "다시 시작할" else "프로젝트가 일을 맡을"} 때까지 이어서 하지 않습니다." },
            )
        }

        // 프로젝트를 풀어야 움직인다. 옮기지 않은 기록과 보관한 프로젝트의 것은 볼 수만 있다.
        private fun ofPaused(detail: TaskDetail, cause: FixCause?, pullRequest: PullRequestDetail?): NowDetail {
            val task: Task = detail.history.task
            val hold: ProjectHold? = detail.hold
            return when (task.status) {
                TaskStatus.QUEUED -> ofQueued(detail.wait, cause)
                TaskStatus.RUNNING -> ofRunning(detail, cause)
                TaskStatus.PUSHED -> NowDetail("PR을 열지 못하고 있습니다", "warning", next = "변경은 푸시했지만 ${hold?.cause.orEmpty()} PR을 열 수 없습니다. 프로젝트를 다시 쓸 수 있게 되면 이어서 엽니다.")
                TaskStatus.ASKED -> NowDetail("답을 기다리다 멈춘 작업입니다", "plain", detail.history.inquiries.filter { it.status == InquiryStatus.OPEN }.map { "${it.id.label}. ${it.content.question}" }, "${hold?.cause.orEmpty()} 볼 수만 있습니다.")
                TaskStatus.FAILED -> ofFailed(detail, cause, pullRequest, giveUp = null)
                // 일을 맡지 않는 프로젝트의 PR은 읽지 않는다(PullRequestRepository.findToTrack). 자동 병합도 댓글로 시키는 것도 되지 않는다.
                else -> NowDetail(
                    "프로젝트가 멈춰 PR을 읽지 않고 있습니다", "plain",
                    listOfNotNull("${hold?.cause.orEmpty()} ADE가 이 PR을 읽지 않습니다. 이미 병합했거나 CI가 바뀌었을 수 있습니다.", pullRequest?.conflict), "먼저 끝내려면 PR을 직접 확인해 주세요.", pullRequest?.link,
                )
            }
        }

        private fun ofQueued(wait: TaskWait?, cause: FixCause?): NowDetail = when {
            wait != null && wait.stoppedBy.isNotEmpty() -> NowDetail("선행 작업이 멈춰 시작할 수 없습니다", "warning", prior = wait.stoppedBy.first().task.id.value)
            wait != null && wait.after.isNotEmpty() -> ofBlocked(wait.fronts.firstOrNull() ?: wait.after.first(), wait.after)
            // 사람이 풀어야 시작한다.
            wait != null && !wait.isRestored && (wait.hold != null || wait.goal != null || wait.disk != null || !wait.agentRegistered) -> NowDetail("시작하지 못하고 있습니다", "warning")
            else -> NowDetail(
                when (cause) {
                    null -> "시작을 기다립니다"
                    is FixCause.MergeReview -> "병합 전 리뷰를 기다립니다"
                    else -> "PR을 고칠 차례를 기다립니다"
                },
                "plain", next = "지금 할 일은 없습니다.",
            )
        }

        // 맨 앞의 작업이 사람을 기다리면 이 작업도 그 사람을 기다린다.
        private fun ofBlocked(front: PriorTask, after: List<PriorTask>): NowDetail {
            val name: String = "#${front.task.issueNumber}${front.task.scope?.let { " $it" }.orEmpty()}"
            // 사이에 다른 작업이 있으면 맨 앞의 것이 병합돼도 바로 시작하지 않는다.
            val start: String = when {
                after.size > 1 -> "병합되고 나머지 선행 작업도 모두 끝나면 자동으로 시작합니다."
                front.task.id == after.single().task.id -> "병합되면 자동으로 시작합니다."
                else -> "병합된 뒤 그 사이의 작업까지 차례로 병합되면 자동으로 시작합니다."
            }
            return when (front.task.status) {
                TaskStatus.ASKED -> NowDetail("선행 작업($name)이 답을 기다립니다", "warning", next = "그 질문에 답해야 이어 갑니다. PR이 $start", prior = front.task.id.value)
                TaskStatus.FAILED, TaskStatus.CANCELED -> NowDetail("선행 작업($name)의 PR을 끝내야 시작합니다", "warning", next = "그 PR을 고치던 일이 멈췄습니다. PR이 $start", prior = front.task.id.value)
                // 사람이 병합할지 ADE가 병합할지는 그 작업에 나온다.
                TaskStatus.PR_OPENED -> NowDetail("선행 작업을 기다립니다", "plain", next = "${name}의 PR이 $start 그 PR에 사람이 할 일이 있는지는 그 작업에서 봅니다.", prior = front.task.id.value)
                else -> NowDetail("선행 작업을 기다립니다", "plain", next = "${name}의 PR이 $start")
            }
        }

        private fun ofRunning(detail: TaskDetail, cause: FixCause?): NowDetail {
            // agent는 끝났고 서버가 검증하거나 푸시하고 있다.
            val finished: Boolean = detail.history.attempts.lastOrNull()?.isReusableFor(detail.history.task) == true
            val title: String = when (cause) {
                is FixCause.MergeReview -> if (detail.fix?.isDeepReview == true) "PR의 심층 리뷰를 진행하고 있습니다" else "PR을 리뷰하고 있습니다"
                is FixCause.CiFailure -> "PR의 CI 실패를 고치고 있습니다"
                is FixCause.ReviewRequest -> "PR에서 요청한 작업을 진행하고 있습니다"
                is FixCause.Findings -> "리뷰에서 지적받은 것을 고치고 있습니다"
                is FixCause.Conflict -> "PR의 충돌을 해결하고 있습니다"
                null -> if (detail.history.task.kind == TaskKind.PLAN) "목표를 이슈로 나누고 있습니다" else if (finished) "에이전트가 끝나 결과를 확인하고 있습니다" else "에이전트가 이슈를 처리하고 있습니다"
            }
            val next: String = when (cause) {
                is FixCause.MergeReview -> "문제가 없고 자동 병합할 수 있는 PR이면 ADE가 병합하고, 아니면 판정 결과와 함께 승인을 요청합니다. 수정할 사항이 있으면 한 번 자동으로 수정하고, 그래도 남아 있으면 여기에서 알려 드립니다."
                is FixCause.Findings -> "끝나면 PR에 커밋을 더하고, CI와 리뷰를 다시 합니다."
                null -> if (detail.history.task.kind == TaskKind.PLAN) "끝나면 나눈 이슈마다 작업을 시작합니다." else "끝나면 PR을 엽니다."
                else -> "끝나면 PR에 커밋을 더합니다."
            }
            return NowDetail(title, "running", next = next)
        }

        private fun ofPullRequest(detail: TaskDetail, pullRequest: PullRequestDetail): NowDetail {
            val reasons: List<String> = listOfNotNull(pullRequest.conflict, pullRequest.autoMerge)
            // 최종 결정권자가 Approve해, 취소한 뒤에도 자동 병합이 이어서 본다(TurnSql).
            val isTakenUp: Boolean = detail.autoMerge?.let { it.status != AutoMergeStatus.HELD && it.updatedAt.isAfter(detail.history.task.updatedAt) } == true
            fun of(title: String, tone: String, next: String? = null): NowDetail =
                if (detail.history.task.status != TaskStatus.CANCELED || isTakenUp) NowDetail(title, tone, reasons, next, pullRequest.link)
                else NowDetail(
                    if (detail.fix?.cause is FixCause.MergeReview) "병합 전 리뷰를 취소했고 PR은 열려 있습니다" else "고치기를 취소했고 PR은 열려 있습니다", tone, listOf("$title.") + reasons,
                    "${retryOf(detail.hold)} PR을 직접 고치거나 병합해도 됩니다.", pullRequest.link,
                )
            return when (detail.turn.turn) {
                Turn.CONFLICT -> of("PR의 충돌을 풀어야 합니다", "critical")
                Turn.CI ->
                    if (detail.pullRequest?.ciStatus == CiStatus.STOPPED) of("PR의 CI가 멈췄습니다", "warning", "취소됐거나 승인을 기다리는 검사가 있습니다. PR에서 확인해 주세요.")
                    else of("PR의 CI가 실패했습니다", "critical", "ADE가 자동으로 수정을 시작하지 않으면 직접 수정하거나, PR에 /ade 댓글을 작성해 맡겨 주세요.")
                Turn.BASE -> of("기준 브랜치의 CI 문제를 해결해 주세요", "warning", "해결되면 ADE가 이어서 진행합니다. 기다리지 않으려면 PR을 직접 병합해 주세요.")
                Turn.HELD -> of("PR을 검토하고 병합해 주세요", "review", "GitHub의 Approve나 Request changes 리뷰로도 정할 수 있습니다. 방법은 ADE가 PR에 남긴 댓글에 있습니다.".takeIf { detail.autoMerge?.awaitsApproval == true })
                Turn.UNREAD -> of("PR을 검토하고 병합해 주세요", "review")
                Turn.CHECK -> of("PR의 CI가 끝나기를 기다립니다", "running", if (detail.autoMerge == null || detail.autoMerge.status == AutoMergeStatus.HELD) "통과하면 검토할 차례입니다. 먼저 봐도 됩니다." else "통과하면 ADE가 이어서 봅니다.")
                Turn.MERGE -> NowDetail("ADE가 확인하고 있는 PR입니다", "running", listOfNotNull(pullRequest.autoMerge))
                Turn.LIMIT -> NowDetail("ADE가 병합하기를 멈춘 PR입니다", "warning", reasons, "목표가 이어 가면 다시 합니다.", pullRequest.link)
                else -> of("PR을 검토하고 병합해 주세요", "review", "수정할 내용이 있으면 PR에 Request changes 리뷰나 /ade로 시작하는 댓글을 남겨 주세요. ADE가 수정합니다.")
            }
        }

        private const val PLAN_OVER = "목표가 끝났거나 다음 회차로 넘어가 다시 하지 않습니다."
    }
}

// 작업이 지나는 단계 하나.
class StepDetail(
    val label: String,
    // 실제로 남은 기록. 예: #12, 통과. 아직 하지 않은 단계에는 없다.
    val note: String?,
    val tone: String,
    // 지금 여기에 있다.
    val current: Boolean,
    // 아직 하지 않았다.
    val todo: Boolean,
) {
    companion object {
        // 검증과 CI는 기록이 있을 때만 넣는다. 없는 저장소가 있어 있을 것이라고 말할 수 없다.
        fun allOf(detail: TaskDetail, pullRequest: PullRequestDetail?, times: Times): List<StepDetail> {
            val task: Task = detail.history.task
            // PR을 고친 시도는 빼고 본다.
            val first: List<AttemptRecord> = detail.history.attempts.filter { it.fixNumber == 0 }
            val current: Step? = currentOf(detail)
            val shown: List<Step> = Step.entries.filter {
                when (it) {
                    // 밖에서 연 PR에는 ADE가 한 일이 없다.
                    Step.QUEUE, Step.RUN -> task.kind != TaskKind.REVIEW
                    // 지나갔다면 통과한 기록이 있을 때만 통과했다고 말할 수 있다.
                    Step.CHECK -> it == current || first.any { attempt -> attempt.checks.isNotEmpty() } || (current != null && current < it && first.any { attempt -> attempt.checkFailure != null })
                    Step.CI -> it == current || detail.pullRequest?.ciStatus != null
                    Step.PULL_REQUEST, Step.MERGE -> task.status != TaskStatus.NO_CHANGES && task.kind != TaskKind.PLAN
                }
            }
            return shown.map { step ->
                when {
                    step == current -> currentStep(step, detail, pullRequest, times)
                    current != null && step > current -> StepDetail(step.label, null, "plain", current = false, todo = true)
                    else -> doneStep(step, detail, times)
                }
            }
        }

        // 끝난 작업이면 없다.
        private fun currentOf(detail: TaskDetail): Step? {
            val task: Task = detail.history.task
            val last: AttemptRecord? = detail.history.attempts.lastOrNull()
            val pullRequest: PullRequest? = detail.pullRequest
            if (detail.end != null) return null
            return when (task.status) {
                TaskStatus.NO_CHANGES -> null
                TaskStatus.PUSHED -> Step.PULL_REQUEST
                TaskStatus.PR_OPENED -> when {
                    pullRequest?.conflicted == true -> Step.MERGE
                    pullRequest?.ciStatus != null && pullRequest.ciStatus != CiStatus.PASSED -> Step.CI
                    else -> Step.MERGE
                }
                else -> when (detail.fix?.cause) {
                    is FixCause.CiFailure -> Step.CI
                    is FixCause.ReviewRequest -> Step.PULL_REQUEST
                    is FixCause.MergeReview, is FixCause.Findings, is FixCause.Conflict -> Step.MERGE
                    null -> when {
                        last == null -> if (task.status == TaskStatus.RUNNING || task.status == TaskStatus.ASKED) Step.RUN else Step.QUEUE
                        task.status == TaskStatus.FAILED && last.checkFailure != null -> Step.CHECK
                        // 검증까지 통과했으면 push하거나 PR을 여는 중이었다.
                        last.isReusableFor(task) && last.checks.isNotEmpty() -> Step.PULL_REQUEST
                        else -> Step.RUN
                    }
                }
            }
        }

        private fun currentStep(step: Step, detail: TaskDetail, pullRequest: PullRequestDetail?, times: Times): StepDetail {
            val task: Task = detail.history.task
            val badge: Badge = when {
                task.status == TaskStatus.PR_OPENED && step == Step.CI -> pullRequest?.link?.ci?.let { Badge(it.label.removePrefix("CI "), it.tone) }
                task.status == TaskStatus.PR_OPENED -> pullRequest?.link?.conflict
                task.status == TaskStatus.RUNNING && detail.fix != null -> Badge(if (detail.fix?.cause is FixCause.MergeReview) "리뷰 중" else "수정 중", "running")
                else -> null
            } ?: Badge.of(task.status, detail.pullRequest?.state ?: PullRequestState.OPEN)
            val running: AttemptRecord? = detail.history.attempts.lastOrNull()?.takeIf { task.status == TaskStatus.RUNNING && it.status == AttemptStatus.RUNNING }
            val note: String = if (step == Step.QUEUE && task.status == TaskStatus.QUEUED) times.moment(task.createdAt).text else listOfNotNull(badge.label, running?.let { times.took(it.startedAt, null) }).joinToString(", ")
            return StepDetail(step.label, note, badge.tone, current = true, todo = false)
        }

        private fun doneStep(step: Step, detail: TaskDetail, times: Times): StepDetail {
            val pullRequest: PullRequest? = detail.pullRequest
            // PR을 고친 시도는 빼고 센다.
            val attempts: Int = detail.history.attempts.count { it.fixNumber == 0 }
            val (note: String?, tone: String) = when (step) {
                Step.QUEUE -> times.moment(detail.history.task.createdAt).text to "good"
                Step.RUN -> (if (detail.history.task.status == TaskStatus.NO_CHANGES && detail.history.task.kind != TaskKind.PLAN) "변경 없음" else "${attempts}회".takeIf { attempts > 0 }) to "good"
                Step.CHECK -> "통과" to "good"
                Step.PULL_REQUEST -> pullRequest?.let { "#${it.number}" } to "good"
                // 통과하지 않은 채로 사람이 병합하거나 닫았을 수 있다.
                Step.CI -> when (pullRequest?.ciStatus) {
                    CiStatus.PASSED, null -> "통과" to "good"
                    CiStatus.FAILED -> "실패" to "critical"
                    CiStatus.RUNNING, CiStatus.STOPPED -> "미완료" to "plain"
                }
                Step.MERGE -> if (detail.end == PullRequestState.MERGED) "병합됨" to "good" else "닫힘" to "plain"
            }
            return StepDetail(step.label, note, tone, current = false, todo = false)
        }
    }
}

// 지나가는 순서다.
private enum class Step(val label: String) {
    QUEUE("대기"),
    RUN("실행"),
    CHECK("검증"),
    PULL_REQUEST("PR"),
    CI("CI"),
    MERGE("병합"),
}

// 기다리는 작업이나 분석이 지금 실행되지 않는 이유.
fun waitsOf(wait: TaskWait?, times: Times): List<String> = when {
    wait == null -> listOf("차례를 기다립니다.")
    wait.hold != null -> listOf(messageOf(wait.hold))
    wait.goal != null -> listOf(messageOf(wait.goal))
    wait.isRestored -> listOf("백업에서 되살린 작업입니다. 이미 연 PR이 있는지 GitHub에서 확인하고 있습니다.")
    wait.disk != null -> listOfNotNull(messageOf(wait.disk), wait.missingAgent?.let { messageOf(it) })
    wait.missingAgent != null -> listOf(messageOf(wait.missingAgent))
    else -> wait.resources.map { "${it.resource.name}: ${it.reason.description}.${it.until?.let { until -> " ${times.moment(until).adverb} 다시 봅니다." }.orEmpty()}" }
}

fun messageOf(missing: MissingAgent): String {
    val name: String = missing.name?.let { "($it)" }.orEmpty()
    // 실행기는 바꿀 수 없어 같은 이름으로 다시 등록하라고 하지 않는다.
    return if (missing.isAnalyst) "맡을 에이전트${name}가 분석만 하는 에이전트라 작업을 맡지 못합니다. 기본 에이전트를 작업을 맡는 것으로 바꾸면 시작합니다."
    else "맡을 에이전트${name}가 등록되어 있지 않습니다. 등록하면 시작합니다."
}

fun messageOf(hold: ProjectHold): String = when (hold) {
    ProjectHold.PAUSED -> "프로젝트를 멈춰 두었습니다. 다시 시작하면 이어서 합니다."
    ProjectHold.BLOCKED -> "저장소를 볼 권한을 잃었거나 프로젝트를 보관했습니다. 권한을 되찾아 다시 시작할 때까지 기다립니다."
    ProjectHold.NOT_ACTIVE -> "프로젝트를 아직 시작하지 않았습니다. 프로젝트를 시작하면 이어서 합니다."
    ProjectHold.NOT_MIGRATED -> "프로젝트로 옮기지 않은 기록입니다. 볼 수만 있고 시작하지 않습니다."
}

fun messageOf(hold: GoalHold): String = when (hold) {
    GoalHold.LIMITED -> "이 작업이 속한 목표가 상한에 닿았습니다. 목표를 계속하기로 하면 이어서 합니다."
    GoalHold.ENDED -> "이 작업이 속한 목표가 끝났거나 멈췄습니다. 따로 하려면 취소한 뒤 다시 맡깁니다."
    GoalHold.REVISING -> "목표의 지시가 바뀌어, 이 작업을 이어 갈지 다시 정하고 있습니다. 정하면 이어서 합니다."
}

// PR의 상태를 GitHub에서 읽지 않고 댓글로 시킨 것도 하지 않는 이유.
val ProjectHold.cause: String
    get() = when (this) {
        ProjectHold.PAUSED -> "프로젝트를 멈춰 두어"
        ProjectHold.BLOCKED -> "저장소를 볼 권한을 잃었거나 프로젝트를 보관해"
        ProjectHold.NOT_ACTIVE -> "프로젝트를 아직 시작하지 않아"
        ProjectHold.NOT_MIGRATED -> "프로젝트로 옮기지 않은 기록이라"
    }

// 하던 일을 끝내고 다시 맡기는 것을 받는지. ProjectStanding.isWritable과 같아야 한다.
val ProjectHold.isWritable: Boolean get() = this == ProjectHold.PAUSED

fun messageOf(shortage: DiskShortage): String =
    "서버의 디스크가 ${shortage.free.toMegabytes()}MB 남아 새 작업과 분석을 시작하지 않습니다. ${shortage.required.toMegabytes()}MB가 되면 다시 시작합니다. 무엇을 지울지는 docs/running.md의 '디스크가 차면'에 있습니다."

// 먼저 끝나야 할 작업.
class PriorTaskLink(
    val id: String,
    val label: String,
    val badge: Badge,
) {
    companion object {
        fun of(prior: PriorTask) = with(prior.task) { PriorTaskLink(id.value, "#$issueNumber${scope?.let { " $it" }.orEmpty()}", Badge.of(status, prior.pullRequestState)) }
    }
}

// 앞의 작업이 멈춰 이 작업도 멈췄다.
class StopDetail(
    val id: String,
    val reason: String,
    // 이어 가려면 할 일.
    val remedy: String,
) {
    companion object {
        fun of(blocker: PriorTask) = StopDetail(
            id = blocker.task.id.value,
            reason = "${stopReasonOf(blocker)}. 그대로 두면 시작하지 않습니다.",
            remedy = if (blocker.task.isUndecided) "그 작업의 화면에서 근거를 보고 \"완료로 처리\"를 ${if (blocker.task.scope == null) "누르거나, 그 이슈에 /ade로 다시 맡기면" else "누르면"} 이어 갑니다. 그만둘 것이면 이 작업을 취소합니다."
            else if (blocker.pullRequestState == PullRequestState.CLOSED) "그 PR을 다시 열어 병합하면 이어 갑니다. 병합하지 않을 것이면 ${if (blocker.task.scope == null) "그 이슈에 /ade로 다시 맡기거나, " else ""}이 작업을 취소하고 새로 맡깁니다."
            else "그 작업을 다시 맡겨 끝나면 이어 갑니다. 그만둘 것이면 이 작업을 취소하고 새로 맡깁니다.",
        )
    }
}

// 뒤의 작업까지 멈추게 한 까닭. 목록과 상세가 같은 말을 쓴다.
fun stopReasonOf(blocker: PriorTask): String = "선행 작업(#${blocker.task.issueNumber}${blocker.task.scope?.let { " $it" }.orEmpty()})" + when {
    blocker.pullRequestState == PullRequestState.CLOSED -> "의 PR이 닫혔습니다"
    blocker.task.isUndecided -> "이 코드 변경 없이 끝났지만, 정말 변경할 내용이 없는지 확인하지 못했습니다"
    blocker.task.status == TaskStatus.CANCELED -> "을 취소했습니다"
    else -> "이 실패했습니다"
}

class PullRequestDetail(
    val link: PullRequestLink,
    val badge: Badge,
    // 예: 2일 전에 열었습니다. 사람이 커밋을 2개 더했습니다.
    val summary: String,
    // 열린 PR이 충돌했으면 어떻게 푸는지.
    val conflict: String?,
    // 스스로 병합했거나 하지 않은 이유. 자동 병합과 관계없으면 없다.
    val autoMerge: String?,
) {
    companion object {
        fun of(pullRequest: PullRequest, autoMerge: AutoMergeState?, task: Task, turn: Turn, site: GitHubSite, times: Times, hold: ProjectHold? = null): PullRequestDetail {
            // 스스로 병합한 것은 GitHub에서 다시 읽기 전에도 병합된 것이다(TaskDetail.end).
            val state: PullRequestState = if (autoMerge?.status == AutoMergeStatus.MERGED) PullRequestState.MERGED else pullRequest.state
            val open: Boolean = state == PullRequestState.OPEN
            return PullRequestDetail(
                link = PullRequestLink.of(pullRequest, task.repo, site).let { if (open) it else PullRequestLink(it.number, it.href, ci = null, conflict = null, it.base) },
                badge = Badge.of(TaskStatus.PR_OPENED, state).let { if (open) Badge("열림", it.tone) else it },
                summary = listOfNotNull(
                    "${times.moment(pullRequest.openedAt).adverb} 열었습니다.",
                    pullRequest.endedAt?.let { "${times.moment(it).adverb} 끝났습니다." },
                    pullRequest.personCommits.takeIf { it > 0 }?.let { "사람이 커밋을 ${it}개 더했습니다." },
                ).joinToString(" "),
                conflict = when {
                    // 밖에서 연 PR이면 판정하지 않는 까닭(autoMerge)에 나온다.
                    !open || !pullRequest.conflicted || task.kind == TaskKind.REVIEW -> null
                    hold != null -> "기준 브랜치와 충돌해 병합할 수 없습니다. PR에서 직접 풀어 주세요."
                    // Goal의 PR은 스스로 푼다(ConflictFixStarter).
                    else -> "기준 브랜치와 충돌해 병합할 수 없습니다. ${if (task.goalId == null) "PR에 /ade 댓글을 작성하면 ADE가 해결합니다." else "ADE가 자동으로 해결을 시작하지 않으면 PR에 /ade 댓글을 작성해 맡겨 주세요."}"
                },
                autoMerge = when {
                    autoMerge?.status == AutoMergeStatus.MERGED -> "ADE가 자동 병합했습니다."
                    !open || hold != null -> null
                    turn == Turn.UNREAD -> "한 시간 넘게 GitHub에서 이 PR을 읽지 못했습니다. PR에서 직접 확인해 주세요."
                    autoMerge == null -> null
                    task.kind == TaskKind.REVIEW -> autoMerge.reason.orEmpty().replace("`", "")
                    // 이유에는 GitHub의 댓글에 쓰는 표시(`)가 있다.
                    autoMerge.status == AutoMergeStatus.HELD -> "직접 확인해 주세요: ${autoMerge.reason.orEmpty().replace("`", "")}"
                    else -> "리뷰와 병합: ${autoMerge.reason.orEmpty()}"
                },
            )
        }
    }
}

class AttemptDetail(
    val number: Int,
    // PR을 고치는 시도면 무엇을 고치는지. 이슈를 맡은 첫 일이면 없다.
    val fix: String?,
    val badge: Badge,
    // 처음부터 펼쳐 둔다.
    val latest: Boolean,
    val started: Moment,
    val took: String,
    // 예: kotlin-backend 2번 버전, claude-opus-5-6
    val agent: String,
    val resource: String,
    val resourceReason: String?,
    val failureReason: String?,
    val finalResponse: RenderedText?,
    val reviewParts: String?,
    // ADE가 이 시도의 결과를 어떻게 검증했는지. 검증하지 않는 일이거나 아직 끝나지 않았으면 없다.
    val checks: ChecksDetail?,
    val usage: UsageTotal?,
    val models: List<ModelRow>,
    val quotas: List<String>,
) {
    companion object {
        fun of(attempt: AttemptRecord, fix: TaskFix?, task: Task, asked: Boolean, latest: Boolean, times: Times) = with(attempt) {
            AttemptDetail(
                number = number,
                fix = fix?.cause?.label,
                // agent는 끝났지만 검증이나 푸시에서 걸렸다. 이유는 failureReason에 있다.
                badge = when {
                    checkFailure != null -> Badge("검증 실패", "critical")
                    asked -> Badge("질문함", "warning")
                    rejected -> Badge("거절됨", "critical")
                    else -> Badge.of(status)
                },
                latest = latest,
                started = times.moment(startedAt),
                took = times.took(startedAt, finishedAt),
                agent = "$agentName${agentVersion?.let { " v$it" }.orEmpty()}, $model",
                resource = resourceName,
                resourceReason = resourceReason,
                failureReason = failureReason,
                finalResponse = finalResponse?.let { RenderedText.of(it) },
                reviewParts = reviewParts,
                checks = when {
                    // 리뷰는 검증을 먼저 하고 그 결과를 agent에 넘긴다. 기록이 없으면 검증하기 전에 끝났거나, 검증을 하지 않던 때의 리뷰다.
                    fix?.cause is FixCause.MergeReview -> verification?.let { ChecksDetail.of(it, times) }
                    task.kind == TaskKind.PLAN || status != AttemptStatus.SUCCEEDED -> null
                    else -> ChecksDetail.of(attempt, task, times)
                },
                usage = UsageTotal.of(listOf(this)),
                models = usage?.models.orEmpty().map { ModelRow.of(it) },
                quotas = quotas.map { quotaOf(it, times) },
            )
        }

        private fun quotaOf(quota: QuotaUsage, times: Times): String = with(quota) {
            val used: String = listOfNotNull(firstUtilization, lastUtilization).map { percent(it) }.distinct().joinToString(" → ").ifEmpty { "알 수 없음" }
            "${quotaName(window)} $used${resetsAt?.let { ", ${times.moment(it).text} 초기화" }.orEmpty()}"
        }
    }
}

class FixDetail(
    val number: Int,
    val label: String,
    // 시킨 댓글의 주소. CI 실패면 없다.
    val href: String?,
    val result: String,
    val created: Moment,
) {
    companion object {
        fun of(fix: TaskFix, task: Task, times: Times) = FixDetail(
            number = fix.number,
            label = fix.cause.label,
            href = (fix.cause as? FixCause.ReviewRequest)?.url,
            result = when (fix.result) {
                FixResult.PUSHED -> "푸시함"
                FixResult.NO_CHANGES -> "변경 없음"
                FixResult.APPROVED -> "승인함"
                FixResult.ESCALATED -> "통과, 변경 등급이 높아 확인 필요"
                FixResult.RETURNED -> "수정 필요"
                FixResult.HELD -> "확인 필요"
                FixResult.DROPPED -> "중단됨: PR이 종료되거나 새 커밋이 추가됐거나, ${if (fix.cause is FixCause.MergeReview || fix.cause is FixCause.Findings) "PR을 리뷰하지 않도록 설정이 변경됐거나, " else ""}백업에서 복구됨"
                // 작업이 하는 일은 하나뿐이라, 지금 하는 일이 아니면 끝내지 못한 것이다.
                null -> when {
                    fix.number != task.fixNumber || task.status.isEnded -> "미완료"
                    task.status == TaskStatus.QUEUED -> "대기 중"
                    task.status == TaskStatus.ASKED -> "답변 필요"
                    else -> if (fix.cause is FixCause.MergeReview) "리뷰 중" else "수정 중"
                }
            },
            created = times.moment(fix.createdAt),
        )
    }
}

private val FixCause.label: String
    get() = when (this) {
        is FixCause.CiFailure -> "CI 수정 ($jobs)"
        is FixCause.ReviewRequest -> "${if (PullRequestWriter.REVIEW in url) "리뷰" else "댓글"} 반영 ($author)"
        is FixCause.MergeReview -> if (deepFor == null) "병합 전 리뷰 ($reviewer)" else "심층 리뷰 ($reviewer)"
        is FixCause.Findings -> "리뷰 지적 수정"
        is FixCause.Conflict -> "충돌 해결"
    }

class UsageTotal(
    val tokens: String,
    // 모르는 모델이 있으면 아는 것만 더한다. 하나도 모르면 없다.
    val cost: String?,
    // 다 세지 못했으면 그 이유. 화면에 그대로 쓴다.
    val note: String?,
) {
    companion object {
        // 쓴 양을 아는 시도가 하나도 없으면 null이다.
        fun of(attempts: List<AttemptRecord>): UsageTotal? =
            of(attempts.flatMap { it.usage?.models.orEmpty() }, running = attempts.any { it.status == AttemptStatus.RUNNING }, complete = attempts.all { isCounted(it) })

        // complete는 쓴 token을 다 셌는지다.
        fun of(models: List<ModelUsage>, running: Boolean, complete: Boolean): UsageTotal? {
            if (models.isEmpty()) return null
            return UsageTotal(
                tokens = number(models.sumOf { it.inputTokens + it.outputTokens + it.cacheReadTokens + it.cacheWriteTokens }),
                cost = models.mapNotNull { it.estimatedCostUsd }.takeIf { it.isNotEmpty() }?.let { costs -> usd(costs.reduce(BigDecimal::add)) },
                note = listOfNotNull(
                    "실행 중인 것은 끝난 뒤에 더합니다.".takeIf { running },
                    "다 세지 못해 실제로는 더 썼을 수 있습니다.".takeIf { !complete || models.any { it.estimatedCostUsd == null } },
                ).joinToString(" ").ifEmpty { null },
            )
        }

        // 쓴 양이 없으면, 모델을 부르기 전에 끝났거나 아직 실행하는 것만 다 센 것이다. 나머지는 썼지만 읽지 못했다.
        fun isCounted(attempt: AttemptRecord): Boolean = attempt.usage?.complete ?: (attempt.isUnused || attempt.status == AttemptStatus.RUNNING)
    }
}

class ModelRow(
    val model: String,
    val input: String,
    val output: String,
    val cacheRead: String,
    val cacheWrite: String,
    val cost: String,
) {
    companion object {
        fun of(usage: ModelUsage) = with(usage) {
            ModelRow(model, number(inputTokens), number(outputTokens), number(cacheReadTokens), number(cacheWriteTokens), estimatedCostUsd?.let { usd(it) } ?: "—")
        }
    }
}

fun number(value: Long): String = "%,d".format(value)

// 센트보다 작아도 0으로 보이지 않게 한다.
fun usd(value: BigDecimal): String =
    if (value.signum() > 0 && value < BigDecimal("0.01")) "<\$0.01" else "\$${"%,.2f".format(value.setScale(2, RoundingMode.HALF_UP))}"

fun percent(value: BigDecimal): String = "${value.movePointRight(2).setScale(0, RoundingMode.HALF_UP)}%"

// 한도의 종류. Claude Code가 알려 주는 이름이라 모르는 것이 올 수 있다.
fun quotaName(window: String): String = when (window) {
    "five_hour" -> "5시간 한도"
    "seven_day" -> "7일 한도"
    else -> window
}
