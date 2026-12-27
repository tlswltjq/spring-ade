package com.ade.api.ui

import com.ade.domain.AfterMerge
import com.ade.domain.AttemptRecord
import com.ade.domain.AttemptStatus
import com.ade.domain.AutoMergeState
import com.ade.domain.AutoMergeStatus
import com.ade.domain.DiskShortage
import com.ade.domain.FixCause
import com.ade.domain.FixResult
import com.ade.domain.GitHubSite
import com.ade.domain.GoalHold
import com.ade.domain.Inquiry
import com.ade.domain.InquiryStatus
import com.ade.domain.ModelUsage
import com.ade.domain.PriorTask
import com.ade.domain.ProjectHold
import com.ade.domain.PullRequest
import com.ade.domain.PullRequestState
import com.ade.domain.QuotaUsage
import com.ade.domain.Task
import com.ade.domain.TaskDetail
import com.ade.domain.TaskFix
import com.ade.domain.TaskStatus
import com.ade.domain.TaskWait
import java.math.BigDecimal
import java.math.RoundingMode

// 작업 상세 화면에 보여 줄 것. 화면은 여기의 글을 그대로 쓴다.
class TaskDetailPage(
    val id: String,
    val repo: String,
    val repoHref: String,
    val issue: Int,
    val issueHref: String,
    // 이슈의 제목. 모르면 없다.
    val title: String?,
    val scope: String?,
    val badge: Badge,
    // 취소를 받아 멈추는 중이다.
    val canceling: Boolean,
    val cancelable: Boolean,
    val retryable: Boolean,
    val failureReason: String?,
    // 기다리는 작업일 때만 있다. 앞의 작업을 기다리면 waitsFor에, 아니면 이유가 waits에 있다.
    val waits: List<String>,
    val waitsFor: PriorTaskLink?,
    // 앞의 작업이 멈춰 시작할 수 없으면 있다.
    val stop: StopDetail?,
    val instruction: String?,
    val agent: String?,
    val baseBranch: String,
    val submitted: Moment,
    val updated: Moment,
    val pullRequest: PullRequestDetail?,
    // 사람에게 물은 것. 답할 것이 먼저고, 나머지는 새 것부터다.
    val inquiries: List<InquiryCard>,
    // 모든 시도에서 쓴 것. 아직 쓴 것을 모르면 없다.
    val total: UsageTotal?,
    // 연 PR을 고친 일. 아직 시작하지 않은 것도 있다. 새 것부터다.
    val fixes: List<FixDetail>,
    // 새 것부터다.
    val attempts: List<AttemptDetail>,
) {
    companion object {
        fun of(detail: TaskDetail, site: GitHubSite, times: Times): TaskDetailPage = with(detail.history.task) {
            TaskDetailPage(
                id = id.value,
                repo = repo,
                repoHref = TaskListPage.href(repo, null),
                issue = issueNumber,
                issueHref = site.issue(repo, issueNumber),
                title = detail.title,
                scope = scope,
                badge = Badge.of(status, detail.pullRequest?.state),
                canceling = cancelRequested,
                cancelable = cancelable,
                retryable = status == TaskStatus.FAILED || status == TaskStatus.CANCELED,
                failureReason = failureReason,
                waits = if (status == TaskStatus.QUEUED) waitsOf(detail.wait, times) else emptyList(),
                waitsFor = detail.wait?.after?.let { PriorTaskLink.of(it) },
                stop = detail.wait?.stoppedBy?.let { StopDetail.of(it) },
                instruction = instruction,
                agent = agentName,
                baseBranch = baseBranch,
                submitted = times.moment(createdAt),
                updated = times.moment(updatedAt),
                pullRequest = detail.pullRequest?.let { PullRequestDetail.of(it, detail.autoMerge, this, site, times) },
                inquiries = detail.history.inquiries.sortedWith(compareByDescending<Inquiry> { it.status == InquiryStatus.OPEN }.thenByDescending { it.id.value }).map { InquiryCard.of(it, "/ui/tasks/${id.value}", site, times) },
                total = UsageTotal.of(detail.history.attempts),
                fixes = detail.fixes.sortedByDescending { it.number }.map { FixDetail.of(it, this, times) },
                attempts = detail.history.attempts.reversed().mapIndexed { index, attempt ->
                    AttemptDetail.of(attempt, detail.fixes.find { it.number == attempt.fixNumber }, asked = detail.history.inquiries.any { it.attemptId == attempt.id }, latest = index == 0, times)
                },
            )
        }
    }
}

// 기다리는 작업이나 분석이 지금 실행되지 않는 이유.
fun waitsOf(wait: TaskWait?, times: Times): List<String> = when {
    wait == null -> listOf("차례를 기다립니다.")
    wait.hold != null -> listOf(messageOf(wait.hold))
    wait.goal != null -> listOf(messageOf(wait.goal))
    wait.isRestored -> listOf("백업에서 되살린 작업입니다. 이미 연 PR이 있는지 GitHub에서 확인하고 있습니다.")
    wait.disk != null -> listOf(messageOf(wait.disk))
    !wait.agentRegistered -> listOf("맡을 에이전트가 등록되어 있지 않습니다. 등록하면 시작합니다.")
    else -> wait.resources.map { "${it.resource.name}: ${it.reason.description}.${it.until?.let { until -> " ${times.moment(until).adverb} 다시 봅니다." }.orEmpty()}" }
}

fun messageOf(hold: ProjectHold): String = when (hold) {
    ProjectHold.PAUSED -> "프로젝트를 멈춰 두었습니다. 다시 시작하면 이어서 합니다."
    ProjectHold.BLOCKED -> "저장소를 볼 권한을 잃었거나 프로젝트를 보관했습니다. 권한을 되찾아 다시 시작할 때까지 기다립니다."
    ProjectHold.NOT_ACTIVE -> "프로젝트를 아직 활성화하지 않았습니다. 활성화하면 시작합니다."
    ProjectHold.NOT_MIGRATED -> "프로젝트로 옮기지 않은 기록입니다. 볼 수만 있고 시작하지 않습니다."
}

fun messageOf(hold: GoalHold): String = when (hold) {
    GoalHold.LIMITED -> "이 작업이 속한 Goal이 상한에 닿았습니다. Goal을 더 하기로 하면 이어서 합니다."
    GoalHold.ENDED -> "이 작업이 속한 Goal이 끝났거나 멈췄습니다. 따로 하려면 취소한 뒤 다시 맡깁니다."
}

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
            remedy = if (blocker.pullRequestState == PullRequestState.CLOSED) "그 PR을 다시 열어 병합하면 이어 갑니다. 병합하지 않을 것이면 ${if (blocker.task.scope == null) "그 이슈에 /ade로 다시 맡기거나, " else ""}이 작업을 취소하고 새로 맡깁니다."
            else "그 작업을 다시 맡겨 끝나면 이어 갑니다. 그만둘 것이면 이 작업을 취소하고 새로 맡깁니다.",
        )
    }
}

// 뒤의 작업까지 멈추게 한 까닭. 목록과 상세가 같은 말을 쓴다.
fun stopReasonOf(blocker: PriorTask): String = "앞의 작업(#${blocker.task.issueNumber}${blocker.task.scope?.let { " $it" }.orEmpty()})" + when {
    blocker.pullRequestState == PullRequestState.CLOSED -> "의 PR이 닫혔습니다"
    blocker.task.status == TaskStatus.CANCELED -> "을 취소했습니다"
    else -> "이 실패했습니다"
}

class PullRequestDetail(
    val link: PullRequestLink,
    val badge: Badge,
    // 예: 2일 전에 열었습니다. 사람이 commit을 2개 더했습니다.
    val summary: String,
    // 스스로 병합했거나 하지 않은 이유. 자동 병합과 관계없으면 없다.
    val autoMerge: String?,
) {
    companion object {
        fun of(pullRequest: PullRequest, autoMerge: AutoMergeState?, task: Task, site: GitHubSite, times: Times) = PullRequestDetail(
            link = PullRequestLink.of(pullRequest, task.repo, site),
            badge = Badge.of(TaskStatus.PR_OPENED, pullRequest.state).let { if (pullRequest.endedAt == null) Badge("Open", it.tone) else it },
            summary = listOfNotNull(
                "${times.moment(pullRequest.openedAt).adverb} 열었습니다.",
                pullRequest.endedAt?.let { "${times.moment(it).adverb} 끝났습니다." },
                pullRequest.personCommits.takeIf { it > 0 }?.let { "사람이 commit을 ${it}개 더했습니다." },
                "기준 branch와 충돌해 병합할 수 없습니다. ${if (task.goalId == null) "" else "서버가 스스로 풀지 못했으면 "}PR에 /ade라고 댓글을 쓰면 풉니다.".takeIf { pullRequest.conflicted && pullRequest.endedAt == null },
            ).joinToString(" "),
            autoMerge = autoMerge?.let { describe(it, pullRequest) },
        )

        private fun describe(autoMerge: AutoMergeState, pullRequest: PullRequest): String? = when {
            autoMerge.status == AutoMergeStatus.MERGED -> "ADE가 스스로 병합했습니다.${" 그 뒤 기준 branch의 CI가 실패했습니다.".takeIf { autoMerge.after == AfterMerge.FAILED }.orEmpty()}"
            pullRequest.endedAt != null -> null
            // 이유에는 GitHub의 댓글에 쓰는 표시(`)가 있다.
            autoMerge.status == AutoMergeStatus.HELD -> "직접 봐 주세요: ${autoMerge.reason.orEmpty().replace("`", "")}"
            else -> "Auto-merge: ${autoMerge.reason.orEmpty()}"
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
    val finalResponse: String?,
    val checks: List<String>,
    val usage: UsageTotal?,
    val models: List<ModelRow>,
    val quotas: List<String>,
) {
    companion object {
        fun of(attempt: AttemptRecord, fix: TaskFix?, asked: Boolean, latest: Boolean, times: Times) = with(attempt) {
            AttemptDetail(
                number = number,
                fix = fix?.cause?.label,
                // agent는 끝났지만 검증이나 push에서 걸렸다. 이유는 failureReason에 있다.
                badge = when {
                    checkFailure != null -> Badge("Check failed", "critical")
                    asked -> Badge("Asked", "warning")
                    rejected -> Badge("Rejected", "critical")
                    else -> Badge.of(status)
                },
                latest = latest,
                started = times.moment(startedAt),
                took = times.took(startedAt, finishedAt),
                agent = "$agentName${agentVersion?.let { " v$it" }.orEmpty()}, $model",
                resource = resourceName,
                resourceReason = resourceReason,
                failureReason = failureReason,
                finalResponse = finalResponse,
                checks = checks.map { "${it.directory}: ${it.command}" },
                usage = UsageTotal.of(listOf(this)),
                models = usage?.models.orEmpty().map { ModelRow.of(it) },
                quotas = quotas.map { quotaOf(it, times) },
            )
        }

        private fun quotaOf(quota: QuotaUsage, times: Times): String = with(quota) {
            val used: String = listOfNotNull(firstUtilization, lastUtilization).map { percent(it) }.distinct().joinToString(" → ").ifEmpty { "unknown" }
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
                FixResult.PUSHED -> "Pushed"
                FixResult.NO_CHANGES -> "No changes"
                FixResult.APPROVED -> "Approved"
                FixResult.HELD -> "Handed to you"
                FixResult.DROPPED -> "Dropped: 그사이 PR이 끝났거나 commit이 더해졌거나, 백업에서 되살림"
                // 작업이 하는 일은 하나뿐이라, 지금 하는 일이 아니면 끝내지 못한 것이다.
                null -> when {
                    fix.number != task.fixNumber || task.status.isEnded -> "Not finished"
                    task.status == TaskStatus.QUEUED -> "Queued"
                    task.status == TaskStatus.ASKED -> "Needs answer"
                    else -> if (fix.cause is FixCause.MergeReview) "Reviewing" else "Fixing"
                }
            },
            created = times.moment(fix.createdAt),
        )
    }
}

private val FixCause.label: String
    get() = when (this) {
        is FixCause.CiFailure -> "Fix CI ($jobs)"
        is FixCause.ReviewRequest -> "Address comment from $author"
        is FixCause.MergeReview -> "Pre-merge review ($reviewer)"
        is FixCause.Conflict -> "Resolve conflicts"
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
                    "실행 중인 시도는 끝난 뒤에 더합니다.".takeIf { running },
                    "다 세지 못해 실제로는 더 썼을 수 있습니다.".takeIf { !complete || models.any { it.estimatedCostUsd == null } },
                ).joinToString(" ").ifEmpty { null },
            )
        }

        // 자원을 쓰기 전에 끝난 시도도 있어, 쓴 양이 없는 것만으로는 덜 셌다고 하지 않는다. 서버가 멈춘 시도는 썼지만 알 수 없다.
        private fun isCounted(attempt: AttemptRecord): Boolean = attempt.usage?.complete ?: (attempt.status != AttemptStatus.INTERRUPTED)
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
    "five_hour" -> "5-hour limit"
    "seven_day" -> "7-day limit"
    else -> window
}
