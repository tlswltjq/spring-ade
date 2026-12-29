package com.ade.api.ui

import com.ade.domain.AfterMerge
import com.ade.domain.AttemptRecord
import com.ade.domain.AttemptStatus
import com.ade.domain.AutoMergeState
import com.ade.domain.AutoMergeStatus
import com.ade.domain.CheckCommands
import com.ade.domain.CheckOutcome
import com.ade.domain.CheckRecord
import com.ade.domain.CheckSkip
import com.ade.domain.CiStatus
import com.ade.domain.FailureCause
import com.ade.domain.FixCause
import com.ade.domain.FixResult
import com.ade.domain.Inquiry
import com.ade.domain.GitHubSite
import com.ade.domain.PullRequest
import com.ade.domain.PullRequestState
import com.ade.domain.Task
import com.ade.domain.TaskDetail
import com.ade.domain.TaskFix
import com.ade.domain.TaskKind
import com.ade.domain.TaskStatus
import com.ade.domain.Verification
import java.time.Duration

// 결과를 왜 믿을 수 있는지. 누가 무엇을 확인했고 무엇을 확인하지 않았는지를 일어난 순서로 모은다.
class TaskEvidence(
    val rows: List<EvidenceRow>,
) {
    companion object {
        // 확인할 결과가 없으면 null이다. Goal을 나누는 작업이거나 아직 agent를 실행하지 않았다.
        fun of(detail: TaskDetail, site: GitHubSite, times: Times): TaskEvidence? {
            val task: Task = detail.history.task
            if (task.kind == TaskKind.PLAN) return null
            // 밖에서 연 PR은 ADE가 만들지도 실행하지도 않았다.
            if (task.kind == TaskKind.REVIEW) return TaskEvidence(listOfNotNull(ci(detail), review(detail, times), merge(detail, times), afterMerge(detail, site)))
            val choice: AttemptChoice = AttemptChoice.of(detail, times) ?: return null
            val checks: ChecksDetail = ChecksDetail.of(choice.attempt, task, times)
            val rows: List<EvidenceRow> = listOf(reported(choice.attempt, checks, times), checked(choice, checks, detail, times))
            // PR 없이 끝났으면 뒤의 것은 오지 않는다.
            if (detail.pullRequest == null && (task.status == TaskStatus.NO_CHANGES || task.status == TaskStatus.CANCELED)) return TaskEvidence(rows)
            return TaskEvidence(rows + listOfNotNull(ci(detail), review(detail, times), merge(detail, times), afterMerge(detail, site)))
        }

        // agent의 말은 확인한 것이 아니라, 끝났어도 통과한 것처럼 보이지 않게 한다.
        private fun reported(attempt: AttemptRecord, checks: ChecksDetail, times: Times): EvidenceRow = when {
            attempt.status == AttemptStatus.RUNNING -> EvidenceRow.todo("agent", "에이전트의 보고", "에이전트가 아직 일하고 있습니다.")
            attempt.finalResponse == null -> EvidenceRow("agent", "에이전트의 보고", Badge("보고 없음", "plain"), "에이전트가 남긴 글이 없습니다.", at = attempt.finishedAt?.let { times.moment(it) })
            else -> EvidenceRow(
                "agent", "에이전트의 보고", Badge("보고함", "plain"),
                "에이전트가 직접 작성한 내용이며, ADE가 확인한 결과가 아닙니다.${if (checks.ran) " 테스트 결과는 ADE가 별도로 실행한 아래 검증을 기준으로 확인해 주세요." else ""}",
                link = EvidenceLink("마지막 말 보기(${attempt.number}번째 실행)", "#attempt-${attempt.number}-response", external = false),
                at = attempt.finishedAt?.let { times.moment(it) },
            )
        }

        private fun checked(choice: AttemptChoice, checks: ChecksDetail, detail: TaskDetail, times: Times): EvidenceRow {
            val added: Int = detail.pullRequest?.personCommits ?: 0
            val head: String? = detail.pullRequest?.headCommit
            val pushed: String? = choice.attempt.pushedCommit
            // 통과한 것이 지금의 PR에 대한 말처럼 보이지 않게 한다. 사람이 더하지 않았어도 기준 branch를 합쳤거나 commit을 다시 썼을 수 있다.
            val differs: Boolean = checks.ran && head != null && pushed != null && head != pushed
            // 방금 push해 PR을 아직 다시 읽지 않았다. 적어 둔 것은 고치기 전의 commit이다. 오래 그대로면 누가 앞의 commit으로 되돌린 것이다.
            val unread: Boolean = differs && detail.end == null && detail.fixes.find { it.number == choice.attempt.fixNumber }
                ?.let { head == it.headCommit && it.finishedAt?.isAfter(times.now.minus(UNREAD_LIMIT)) == true } == true
            val stale: Boolean = differs && !unread
            // 검증한 commit을 남기기 전의 것이다. 사람이 더한 것이 있으면 지금의 PR을 본 것이 아니다.
            val behind: Boolean = checks.ran && pushed == null && added > 0 && choice.attempt.fixNumber == 0
            val badge: Badge = when {
                checks.badge.tone == "critical" -> checks.badge
                stale || behind -> Badge("지난 커밋", "warning")
                unread -> Badge("PR 확인 중", "running")
                checks.isPassed && choice.unverified.isNotEmpty() -> Badge("일부만 통과", "warning")
                else -> checks.badge
            }
            val notes: List<String> = checks.notes + listOfNotNull(
                "앞의 커밋(${pushed?.take(COMMIT_LENGTH)})을 검증했습니다. 그 뒤에 바뀐 것은 보지 않았습니다.".takeIf { stale },
                "검증한 커밋(${pushed?.take(COMMIT_LENGTH)})을 방금 PR에 올렸습니다. ADE가 PR을 다시 읽으면 바뀝니다.".takeIf { unread },
                "PR을 고친 시도라 그때 바뀐 파일로 고른 검증입니다.".takeIf { choice.attempt.fixNumber > 0 && checks.ran },
                choice.unverified.ifEmpty { null }?.joinToString(", ", prefix = "PR에는 검증을 통과했다고 할 수 없는 것도 들어 있습니다: ") { (attempt: AttemptRecord, before: ChecksDetail) -> "${attempt.number}번째 실행(${before.badge.label})" },
                choice.later,
                when {
                    added == 0 || stale -> null
                    // 고치기는 사람이 더한 commit에서 시작하기도 해, 언제 더한 것인지 모르면 보지 않았다고 할 수 없다.
                    choice.attempt.fixNumber > 0 -> "사람이 더한 커밋이 ${added}개 있습니다. 이 검증 뒤에 더한 것은 보지 않았습니다."
                    else -> "사람이 더한 커밋 ${added}개는 보지 않았습니다."
                },
            )
            return EvidenceRow("checks", "ADE의 검증", badge, checks.summary, notes, checks.runs, at = checks.at, todo = checks.todo)
        }

        // 늘 PR의 마지막 commit의 것이다. 끝난 PR이면 끝나기 전에 마지막으로 읽은 것이다.
        private fun ci(detail: TaskDetail): EvidenceRow {
            val pullRequest: PullRequest = detail.pullRequest ?: return EvidenceRow.todo("ci", "GitHub CI", "PR을 열면 GitHub의 CI가 확인합니다.")
            val commit: String = "PR의 마지막 커밋${pullRequest.headCommit?.let { "(${it.take(COMMIT_LENGTH)})" }.orEmpty()}"
            val ended: Boolean = detail.end != null
            val (badge: Badge, summary: String) = when (pullRequest.ciStatus) {
                CiStatus.PASSED -> Badge("통과", "good") to "${commit}의 CI가 통과했습니다."
                CiStatus.FAILED -> Badge("실패", "critical") to "${commit}의 CI가 실패했습니다."
                CiStatus.STOPPED -> Badge("중단", "warning") to "${commit}의 CI가 취소됐거나 승인을 기다리며 멈췄습니다."
                CiStatus.RUNNING -> (if (ended) Badge("알 수 없음", "plain") else Badge("진행 중", "running")) to if (ended) "${commit}의 CI를 마지막으로 읽었을 때는 돌고 있었습니다. 그 뒤에 어떻게 끝났는지는 모릅니다." else "${commit}의 CI가 돌고 있습니다."
                null -> Badge("결과 없음", "plain") to if (ended) "${commit}의 CI 기록이 없습니다." else "${commit}의 CI가 아직 없습니다. CI가 없는 저장소일 수도 있습니다."
            }
            val notes: List<String> = listOfNotNull(
                "PR이 끝나기 전에 마지막으로 읽은 것입니다.".takeIf { ended && pullRequest.ciStatus != null && pullRequest.ciStatus != CiStatus.RUNNING },
                "지금은 ADE가 이 PR을 읽지 않아 그사이 바뀌었을 수 있습니다.".takeIf { !ended && detail.hold != null },
            )
            return EvidenceRow("ci", "GitHub CI", badge, summary, notes)
        }

        private fun review(detail: TaskDetail, times: Times): EvidenceRow {
            val state: AutoMergeState? = detail.autoMerge
            val isOutside: Boolean = detail.history.task.kind == TaskKind.REVIEW
            val review: TaskFix? = detail.fixes.lastOrNull { it.cause is FixCause.MergeReview }
            // 이유에는 GitHub의 댓글에 쓰는 표시(`)가 있다.
            val handed: String? = state?.takeIf { it.status == AutoMergeStatus.HELD && detail.end == null }?.reason?.let { "${if (isOutside) "" else "직접 확인이 필요한 이유: "}${it.replace("`", "")}" }
            if (review == null) return when {
                detail.pullRequest == null -> EvidenceRow.todo("review", "ADE의 리뷰", "PR을 열기 전입니다.")
                detail.end == null && state != null && state.status != AutoMergeStatus.HELD -> EvidenceRow.todo("review", "ADE의 리뷰", if (isOutside) state.reason.orEmpty() else "자동 병합하기 전에 ADE가 리뷰합니다.")
                else -> EvidenceRow("review", "ADE의 리뷰", Badge("기록 없음", "plain"), "ADE의 리뷰 기록이 없습니다.", listOfNotNull(handed, "GitHub에서 사람이 한 리뷰는 여기에 나오지 않습니다."))
            }
            val task: Task = detail.history.task
            val current: Boolean = review.number == task.fixNumber && detail.end == null
            val head: String? = detail.pullRequest?.headCommit
            // 앞의 commit을 본 리뷰는 지금의 PR이 괜찮다는 말이 아니다.
            val cause: FixCause.MergeReview = review.cause as FixCause.MergeReview
            // 밖에서 연 PR에 기준 branch를 합치기만 했으면 다시 리뷰하지 않는다.
            val isBaseMerged: Boolean = state != null && head == state.headCommit && review.headCommit in state.earlierHeads
            val old: String? = when {
                review.result !in REVIEWED -> null
                head != null && head != review.headCommit && !isBaseMerged -> "앞의 커밋(${review.headCommit.take(COMMIT_LENGTH)})을 본 리뷰입니다. 그 뒤에 바뀐 것은 보지 않았습니다."
                // 밖에서 연 PR은 프로젝트의 기준 branch가 바뀌면 다시 리뷰한다.
                !cause.isAgainst(task) -> "기준 브랜치가 바뀌기 전에 ${cause.baseBranch}와 비교한 리뷰입니다. 현재 기준 브랜치(${task.baseBranch})와는 비교하지 않았습니다."
                else -> null
            }
            val (badge: Badge, summary: String) = when (review.result) {
                FixResult.APPROVED -> Badge("승인", "good") to "병합 가능하다고 판단했습니다."
                FixResult.ESCALATED -> Badge("확인 필요", "warning") to "병합 가능하다고 판단했지만, 변경 등급이 높아 직접 확인이 필요합니다."
                FixResult.RETURNED -> Badge("수정 필요", "warning") to "수정이 필요하다고 판단했습니다."
                FixResult.HELD -> when {
                    !review.isReviewUnfinished -> Badge("확인 필요", "warning") to "병합 가능하다고 판단하지 않았습니다."
                    state?.status == AutoMergeStatus.HELD -> Badge("확인 필요", "warning") to "리뷰를 완료하지 못해 직접 확인이 필요합니다."
                    // 한 번 더 하거나, 그사이 자동 병합을 껐다.
                    else -> Badge("끝나지 않음", "warning") to "리뷰를 완료하지 못했습니다."
                }
                FixResult.PUSHED, FixResult.NO_CHANGES, FixResult.DROPPED -> Badge("그만둠", "plain") to if (isOutside) "리뷰하는 동안 PR이 종료되거나 변경됐거나, 외부 PR을 맡지 않도록 설정이 변경되어 리뷰를 중단했습니다." else "리뷰하는 동안 PR이 종료되거나 변경되어 리뷰를 중단했습니다."
                null -> when {
                    current && task.status == TaskStatus.RUNNING -> Badge("리뷰 중", "running") to "리뷰하고 있습니다."
                    current && task.status == TaskStatus.QUEUED -> Badge("대기 중", "plain") to "리뷰할 차례를 기다립니다."
                    else -> Badge("끝나지 않음", "plain") to "리뷰를 완료하지 못했습니다."
                }
            }
            val next: String? = state?.takeIf { it.status == AutoMergeStatus.WAITING && review.isReviewUnfinished && old == null && detail.end == null }?.reason?.let { if (isOutside) it else "자동 병합: $it" }
            return EvidenceRow(
                "review", "ADE의 리뷰", if (old == null) badge else if (cause.isAgainst(task)) Badge("지난 커밋", "warning") else Badge("지난 기준 브랜치", "warning"),
                old ?: summary,
                listOfNotNull("그때는 $summary".takeIf { old != null }, "리뷰${if (review.isReviewUnfinished) "할" else "한"} 에이전트: ${cause.reviewer}", review.grade?.let { "등급: ${it.description}" }, cause.deepFor?.let { "자동 병합 규칙을 벗어난 항목이 있어 추가로 진행한 심층 리뷰입니다. ${it.replace("`", "")}" }, "그 뒤에 기준 브랜치를 병합한 커밋은 GitHub CI로만 확인합니다.".takeIf { isBaseMerged && old == null && review.result in REVIEWED }, handed, next),
                report = review.report?.let { RenderedText.of(it) }, at = times.moment(review.finishedAt ?: review.createdAt),
            )
        }

        private fun merge(detail: TaskDetail, times: Times): EvidenceRow = when {
            detail.pullRequest == null -> EvidenceRow.todo("merge", "병합", "PR을 열기 전입니다.")
            detail.end == null -> EvidenceRow.todo("merge", "병합", "PR이 열려 있습니다.")
            detail.end == PullRequestState.CLOSED -> EvidenceRow("merge", "병합", Badge("닫힘", "plain"), "병합하지 않고 PR을 닫았습니다.", at = detail.pullRequest.endedAt?.let { times.moment(it) })
            detail.isMergedByAde -> EvidenceRow("merge", "병합", Badge("ADE가 병합", "good"), detail.mergeAnswer?.let { if (it.answer?.isReview == true) "${it.answer.by}가 GitHub에서 Approve해 ADE가 병합했습니다." else "${it.answer?.by ?: it.decider}가 ${it.id.label}에 병합한다고 답해 ADE가 병합했습니다." } ?: "프로젝트의 자동 병합 규칙에 따라 ADE가 병합했습니다. 사람의 승인은 기다리지 않았습니다.", at = detail.autoMerge?.let { times.moment(it.updatedAt) })
            else -> EvidenceRow("merge", "병합", Badge("사람이 병합", "good"), "ADE가 아니라 사람이 GitHub에서 병합했습니다.", at = detail.pullRequest.endedAt?.let { times.moment(it) })
        }

        // 병합하지 않고 닫았으면 없다.
        private fun afterMerge(detail: TaskDetail, site: GitHubSite): EvidenceRow? {
            if (detail.end == PullRequestState.CLOSED) return null
            if (detail.end == null) return EvidenceRow.todo("after", "병합 뒤 CI", "병합하면 기준 브랜치의 CI를 봅니다.")
            val (badge: Badge, summary: String) = when (detail.pullRequest?.baseCi?.status) {
                AfterMerge.WATCHING -> Badge("확인 중", "running") to "병합한 커밋에서 기준 브랜치의 CI가 끝나기를 기다립니다."
                AfterMerge.PASSED -> Badge("통과", "good") to "병합한 커밋에서 기준 브랜치의 CI가 통과했습니다."
                AfterMerge.FAILED -> if (detail.pullRequest.baseCi.isRecovered) Badge("복구됨", "warning") to "병합한 커밋에서 기준 브랜치의 CI가 실패했지만 그사이 다시 통과했습니다." else Badge("실패", "critical") to "병합한 커밋에서 기준 브랜치의 CI가 실패했습니다."
                AfterMerge.UNKNOWN -> Badge("알 수 없음", "plain") to "병합한 커밋의 CI가 없거나, 끝까지 돌지 않았거나, ADE가 읽지 못해 알 수 없습니다."
                null -> Badge("확인 안 함", "plain") to "병합한 뒤의 CI를 본 기록이 없습니다. 통과했다는 뜻이 아닙니다."
            }
            return EvidenceRow("after", "병합 뒤 CI", badge, summary, listOfNotNull("${detail.hold?.cause} 지금은 ADE가 이 CI를 보지 않습니다.".takeIf { detail.hold != null && detail.pullRequest?.baseCi?.status == AfterMerge.WATCHING }), link = detail.autoMerge?.revertUrl?.substringAfterLast('/')?.toIntOrNull()?.let { EvidenceLink("롤백 PR #$it", site.pullRequest(detail.history.task.repo, it), external = true) })
        }

        // 병합한 근거가 된 답이나 Approve. 규칙에 따라 스스로 병합했으면 없다.
        private val TaskDetail.mergeAnswer: Inquiry? get() = history.inquiries.find { it.id == autoMerge?.inquiryId && it.answer != null }

        private val TaskDetail.isMergedByAde: Boolean get() = autoMerge?.status == AutoMergeStatus.MERGED

        private val REVIEWED: Set<FixResult> = setOf(FixResult.APPROVED, FixResult.ESCALATED, FixResult.RETURNED, FixResult.HELD)
        private const val COMMIT_LENGTH = 7

        // push한 PR을 다시 읽는 데 걸릴 수 있는 시간. 보통은 1분이다.
        private val UNREAD_LIMIT: Duration = Duration.ofMinutes(10)
    }
}

// 한 사람(agent, ADE, GitHub, 사람)이 말하거나 확인한 것 하나.
class EvidenceRow(
    // 화면의 id에 쓴다.
    val key: String,
    // 누가 말했거나 무엇을 확인했는지.
    val label: String,
    val badge: Badge,
    val summary: String,
    val notes: List<String> = emptyList(),
    val runs: List<CheckRow> = emptyList(),
    val link: EvidenceLink? = null,
    // 리뷰한 agent가 쓴 글. 펼쳐야 보인다.
    val report: RenderedText? = null,
    val at: Moment? = null,
    // 아직 하지 않았다.
    val todo: Boolean = false,
) {
    // 짧거나, 무엇이 실패했는지 봐야 하면 처음부터 펼친다.
    val opensRuns: Boolean get() = runs.size <= MAX_OPEN || runs.any { it.badge.tone != "good" }

    companion object {
        private const val MAX_OPEN = 3

        fun todo(key: String, label: String, summary: String) = EvidenceRow(key, label, Badge("아직", "plain"), summary, todo = true)
    }
}

class EvidenceLink(
    val label: String,
    val href: String,
    // GitHub로 나간다.
    val external: Boolean,
)

// 검증 하나.
class CheckRow(
    val command: String,
    val place: String,
    val badge: Badge,
) {
    companion object {
        fun of(check: CheckRecord) = CheckRow(
            check.command, placeOf(check.directory),
            when (check.outcome) {
                CheckOutcome.PASSED -> Badge("통과", "good")
                CheckOutcome.FAILED -> Badge(check.reason?.let { "실패: $it" } ?: "실패", "critical")
                CheckOutcome.SKIPPED -> Badge("건너뜀: 폴더가 지워짐", "plain")
                CheckOutcome.NOT_RUN -> Badge("실행 안 함", "plain")
            },
        )

        private fun placeOf(directory: String): String = if (directory == ".") "저장소 전체" else directory
    }
}

// 시도 하나를 ADE가 어떻게 검증했는지. 하나도 실행하지 않은 것과 통과한 것이 같아 보이지 않게 한다.
class ChecksDetail(
    val badge: Badge,
    val summary: String,
    val notes: List<String> = emptyList(),
    val runs: List<CheckRow> = emptyList(),
    val at: Moment? = null,
    // 아직 하지 않았다.
    val todo: Boolean = false,
    // 하나라도 실행했다.
    val ran: Boolean = false,
) {
    // 코드를 실행한 검증이 모두 통과했다.
    val isPassed: Boolean get() = badge === PASSED

    companion object {
        fun of(attempt: AttemptRecord, task: Task, times: Times): ChecksDetail {
            val verification: Verification? = attempt.verification
            return when {
                attempt.status == AttemptStatus.RUNNING -> ChecksDetail(Badge("아직", "plain"), "에이전트가 끝나면 검증합니다.", todo = true)
                attempt.status != AttemptStatus.SUCCEEDED -> ChecksDetail(Badge("실행 안 함", "plain"), "에이전트가 끝내지 못해 검증하지 않았습니다.")
                verification != null -> of(verification, times)
                // 명령을 실행하기 전에 걸렸거나, 무엇을 실행했는지 남기기 전의 시도다.
                attempt.checkFailure != null -> ChecksDetail(Badge("실패", "critical"), "검증을 통과하지 못했습니다. 이유는 실행 기록에 있습니다.")
                attempt.checks.isNotEmpty() -> ChecksDetail(PASSED, "${attempt.checks.size}개를 실행해 모두 통과했습니다.", notesOf(attempt.checks.map { it.command }), attempt.checks.map { CheckRow.of(CheckRecord(it.directory, it.command, CheckOutcome.PASSED)) }, ran = true)
                attempt.isAsking -> ChecksDetail(Badge("실행 안 함", "plain"), "에이전트가 사람에게 묻고 멈춰 검증하지 않았습니다.")
                attempt.isReusableFor(task) && task.status == TaskStatus.RUNNING -> ChecksDetail(Badge("검증 중", "running"), "ADE가 결과를 검증하고 있습니다.", todo = true)
                attempt.isReusableFor(task) && task.status == TaskStatus.QUEUED -> ChecksDetail(Badge("아직", "plain"), "이어서 검증합니다.", todo = true)
                attempt.isReusableFor(task) && (task.failureCause == FailureCause.CHECK_NOT_RUN || task.failureCause == FailureCause.RESULT_NOT_SAVED) -> ChecksDetail(Badge("끝나지 않음", "warning"), "검증을 끝내지 못했습니다.")
                attempt.isReusableFor(task) && task.status == TaskStatus.CANCELED -> ChecksDetail(Badge("실행 안 함", "plain"), "취소해 검증을 끝내지 않았습니다.")
                else -> ChecksDetail(Badge("알 수 없음", "plain"), "검증한 기록이 없어 알 수 없습니다.")
            }
        }

        fun of(verification: Verification, times: Times): ChecksDetail {
            val checks: List<CheckRecord> = verification.checks
            val at: Moment = times.moment(verification.verifiedAt)
            val changed: String = if (verification.changedFiles == 0) "바뀐 파일이 없어 에이전트가 근거로 든 파일에 맞는 것을 골랐습니다." else "바뀐 파일은 ${verification.changedFiles}개입니다."
            fun count(outcome: CheckOutcome): Int = checks.count { it.outcome == outcome }
            fun detail(badge: Badge, summary: String, notes: List<String> = emptyList(), ran: Boolean = false) = ChecksDetail(badge, summary, notes, checks.map { CheckRow.of(it) }, at, ran = ran)
            val passed: List<CheckRecord> = checks.filter { it.outcome == CheckOutcome.PASSED }
            val left: String = count(CheckOutcome.NOT_RUN).let { if (it == 0) "" else " ${it}개는 실행하지 않았습니다." }
            return when {
                verification.skip == CheckSkip.NONE_CONFIGURED -> detail(NOT_RUN, "프로젝트에 검증 명령이 없어 하나도 실행하지 않았습니다. $changed")
                verification.skip == CheckSkip.NO_MATCH -> detail(NOT_RUN, "바뀐 파일 ${verification.changedFiles}개에 맞는 검증 명령이 없어 하나도 실행하지 않았습니다.")
                verification.skip == CheckSkip.OUTSIDE -> detail(Badge("실행 안 함", "plain"), "외부 PR이라 이 서버에서 코드를 실행하지 않습니다. 테스트는 GitHub의 CI에서 실행합니다.")
                verification.skip == CheckSkip.NO_CHANGES -> detail(Badge("실행 안 함", "plain"), "바뀐 파일이 없어 실행한 검증이 없습니다.")
                count(CheckOutcome.FAILED) > 0 -> detail(Badge("실패", "critical"), "검증 ${checks.size}개 가운데 하나가 실패했습니다.$left $changed", ran = true)
                count(CheckOutcome.NOT_RUN) > 0 -> detail(Badge("끝나지 않음", "warning"), "검증 ${checks.size}개를 끝까지 실행하지 못했습니다.$left $changed", ran = passed.isNotEmpty())
                passed.isEmpty() -> detail(NOT_RUN, "검증을 실행할 폴더가 지워져 하나도 실행하지 않았습니다. $changed")
                // 통과했어도 코드가 맞는지는 아무것도 말해 주지 않는다.
                passed.all { CheckCommands.runsNoCode(it.command) } -> detail(Badge("파일만 확인", "warning"), "${passed.size}개를 실행해 모두 통과했습니다. $changed", notesOf(passed.map { it.command }), ran = true)
                else -> detail(PASSED, "${passed.size}개를 실행해 모두 통과했습니다. $changed", notesOf(passed.map { it.command }), ran = true)
            }
        }

        private fun notesOf(commands: List<String>): List<String> {
            val trivial: List<String> = commands.filter { CheckCommands.runsNoCode(it) }.distinct()
            return when {
                trivial.isEmpty() -> emptyList()
                trivial.size == commands.distinct().size -> listOf("파일만 봅니다. 코드를 실행해 보지는 않았습니다.")
                else -> trivial.map { "$it: 파일만 봅니다." }
            }
        }

        private val PASSED = Badge("통과", "good")
        private val NOT_RUN = Badge("실행 안 함", "warning")
    }
}

// PR에 들어 있는 것을 만든 시도. 아직 push한 것이 없으면 마지막 시도다.
private class AttemptChoice(
    val attempt: AttemptRecord,
    // 뒤에 다른 시도가 있으면 그것이 왜 여기에 없는지.
    val later: String?,
    // PR에 들어 있는 다른 시도 가운데 검증을 통과하지 않은 것.
    val unverified: List<Pair<AttemptRecord, ChecksDetail>> = emptyList(),
) {
    companion object {
        fun of(detail: TaskDetail, times: Times): AttemptChoice? {
            val task: Task = detail.history.task
            fun fixOf(attempt: AttemptRecord): TaskFix? = detail.fixes.find { it.number == attempt.fixNumber }
            // 병합 전 리뷰는 PR을 고치지 않는다.
            val attempts: List<AttemptRecord> = detail.history.attempts.filter { fixOf(it)?.cause !is FixCause.MergeReview }
            // 같은 일을 여러 번 했으면 마지막 것이 앞의 것을 대신했다. 다만 push한 기록이 있으면 그것이다. push한 뒤에 떨어졌어도 PR에는 들어 있다.
            val inPullRequest: List<AttemptRecord> = attempts.filter { attempt ->
                attempt.status == AttemptStatus.SUCCEEDED && (!attempt.rejected || attempt.pushedCommit != null) &&
                    if (attempt.fixNumber == 0) detail.pullRequest != null || task.status == TaskStatus.PUSHED else fixOf(attempt)?.result == FixResult.PUSHED
            }.groupBy { it.fixNumber }.values.map { same -> same.lastOrNull { it.pushedCommit != null } ?: same.last() }
            val pushed: AttemptRecord? = inPullRequest.lastOrNull()
            val unverified: List<Pair<AttemptRecord, ChecksDetail>> = inPullRequest.dropLast(1).map { it to ChecksDetail.of(it, task, times) }.filterNot { (_, checks) -> checks.isPassed }
            val last: AttemptRecord = attempts.lastOrNull() ?: return null
            if (pushed == null || pushed.id == last.id) return AttemptChoice(last, null, unverified.takeIf { pushed != null }.orEmpty())
            val working: Boolean = last.fixNumber == task.fixNumber && !task.status.isEnded && detail.end == null && fixOf(last)?.result == null
            return AttemptChoice(pushed, if (working) "지금 하는 고치기는 아직 PR에 들어 있지 않습니다." else "그 뒤의 고치기는 PR에 더했다는 기록이 없습니다.", unverified)
        }
    }
}
