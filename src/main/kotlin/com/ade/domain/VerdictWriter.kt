package com.ade.domain

import org.springframework.stereotype.Component

// 밖에서 연 PR의 판정을 알리는 댓글을 쓴다. 병합된 뒤에 남기는 리뷰 결과는 ADE가 연 PR의 것도 쓴다. 판정을 맨 앞에 두고, 리뷰한 에이전트의 글은 맨 뒤에 둔다. 닫지 않은 code block이 있어도 앞의 글이 가려지지 않는다.
@Component
class VerdictWriter(
    private val pullRequestWriter: PullRequestWriter,
) {
    // 규칙과 CI, 리뷰를 모두 통과해 ADE가 병합한다. PR만 보고도 왜 병합됐는지 알게 통과한 것을 모두 적는다.
    fun approvedToMerge(candidate: MergeCandidate, review: TaskFix, files: List<ChangedFile>): String = write(
        "**판정: 병합 가능.** ${scopeOf(candidate)} 순서가 되면 ADE가 자동 병합합니다. 병합 전에 댓글을 작성하면 그 내용을 반영해 다시 리뷰합니다.",
        listOfNotNull(
            "GitHub CI",
            "`${(review.cause as FixCause.MergeReview).reviewer}`의 리뷰",
            review.grade?.let { "등급 ${it.description}" },
            "프로젝트의 자동 병합 규칙(변경된 파일 ${files.size}개, ${files.sumOf { it.lines }}줄, 보호 경로 변경 없음)",
            review.cause.deepFor?.let { "추가로 진행한 심층 리뷰. 진행한 이유: $it" },
        ).joinToString("\n", prefix = "통과한 항목:\n") { "- $it" },
        pullRequestWriter.quote(review.report),
    )

    // 최종 결정권자에게 물을 것. 답은 MergeDecision으로 읽는다.
    // 규칙에 걸려 묻는 것이면 reason이 없다. reviews는 함께 보일 리뷰다. isFinal이면 다시 리뷰할 수 없다.
    fun question(candidate: MergeCandidate, reason: String?, reviews: List<TaskFix>, problems: List<RuleProblem>, isFinal: Boolean): InquiryContent {
        val known: String = listOfNotNull(
            reason,
            problems.filterNot { it.reason in reason.orEmpty() }.ifEmpty { null }?.let { (if (reason == null) "" else "프로젝트의 자동 병합 규칙도 충족하지 못했습니다. ") + it.describe() },
            FINAL.takeIf { isFinal },
            "`${candidate.task.baseBranch}` 브랜치와 비교해 커밋 ${candidate.head.take(COMMIT_LENGTH)}까지 ${if (reviews.isEmpty()) "확인" else "리뷰"}했습니다.${if (candidate.pullRequest.ciStatus == null) " $WITHOUT_CI" else " CI는 통과했습니다."}",
        ).joinToString("\n\n")
        // 리뷰한 글은 길어서 맨 뒤에 둔다. 여럿이면 자리를 나눠, 뒤의 것이 말없이 잘리지 않게 한다.
        val written: List<TaskFix> = reviews.filter { it.report != null }
        val titles: List<String> = written.map { review -> write(listOfNotNull("- 판정: 수정 필요".takeIf { review.result == FixResult.RETURNED }, gradeOf(review)).joinToString("\n").ifEmpty { null }, "에이전트의 리뷰:") }
        val room: Int = if (written.isEmpty()) 0 else (InquiryContent.MAX_BACKGROUND_LENGTH - known.length - titles.sumOf { it.length }).coerceAtMost(MAX_REPORTS_LENGTH) / written.size - REPORT_MARGIN
        return InquiryContent.of(
            "PR #${candidate.number}의 현재 코드를 병합할까요?",
            (listOf(known) + written.zip(titles) { review, title -> "$title\n\n${shorten(review.report.orEmpty(), room.coerceAtLeast(REPORT_MARGIN))}" }).joinToString("\n\n"),
            listOf(MergeDecision.MERGE_OPTION, MergeDecision.DECLINE_OPTION),
            // CI가 없으면 합쳐 보아도 확인할 것이 없어 바로 병합한다.
            reason = "1번을 선택하거나 Approve로 리뷰하면 병합합니다. ${if (candidate.pullRequest.ciStatus == null) "" else "기준 브랜치에 새 커밋이 있으면 먼저 반영하고 CI를 다시 확인합니다. "}2번을 선택하거나 Request changes로 리뷰하면 새 커밋이 올라올 때까지 기다립니다. " +
                "의견을 직접 작성하면 그 내용을 리뷰어에게 전달해 다시 리뷰하고, 결정이 필요한 사항이 남아 있으면 다시 요청합니다. 답변한 뒤 새 커밋으로 내용이 달라지면 그 답변은 적용하지 않고 다시 리뷰합니다.",
        )
    }

    // ADE가 연 PR을 최종 결정권자의 Approve로 병합하며 적어 둘 것. PR에는 달지 않고 화면에 보인다. review는 이 변경을 리뷰한 것이다.
    fun approval(candidate: MergeCandidate, approval: Remark, review: TaskFix?): InquiryContent = InquiryContent.of(
        "PR #${candidate.number}의 현재 코드를 병합할까요?",
        listOfNotNull(
            candidate.last?.takeIf { it.status == AutoMergeStatus.HELD }?.let { "자동 병합하지 않은 이유: ${it.reason}" },
            "커밋 ${(approval.review?.commit ?: candidate.head).take(COMMIT_LENGTH)}에 남긴 Approve입니다.${if (candidate.pullRequest.ciStatus == null) " $WITHOUT_CI" else " CI는 통과했습니다."}",
            review?.report?.let { write(gradeOf(review), "에이전트의 리뷰:", shorten(it, MAX_REPORTS_LENGTH)) },
        ).joinToString("\n\n"),
        listOf(MergeDecision.MERGE_OPTION, MergeDecision.DECLINE_OPTION),
        reason = "GitHub에서 Approve로 리뷰하면 병합 승인으로 처리합니다.",
    )

    // 묻지 않은 PR에 Request changes로 리뷰한 것을 적어 둘 것. PR에는 달지 않고 화면에 보인다.
    fun rejection(candidate: MergeCandidate, review: Remark): InquiryContent = InquiryContent.of(
        "PR #${candidate.number}의 현재 코드를 병합할까요?",
        listOfNotNull(
            "커밋 ${(review.review?.commit ?: candidate.head).take(COMMIT_LENGTH)}에 남긴 Request changes입니다. 리뷰: ${review.url}",
            InquiryRemark.textOf(review).cutTo(MAX_REPORTS_LENGTH).trim().ifEmpty { null }?.let { "요청 내용:\n\n$it" },
        ).joinToString("\n\n"),
        listOf(MergeDecision.MERGE_OPTION, MergeDecision.DECLINE_OPTION),
        reason = "GitHub에서 Request changes로 리뷰하면 새 커밋이 올라올 때까지 병합하지 않습니다.",
    )

    // 정한 대로 병합하지 못하고 있다.
    fun blocked(decider: String, reason: String): String = "${pullRequestWriter.mention(listOf(decider))}**병합할 수 있지만 아직 완료하지 못했습니다.** $reason 문제가 해결되면 이어서 병합합니다."

    // 병합하기 전에 사람이 볼 것이 있으면 적는다. problems는 규칙에 걸린 것이고, reason은 그 밖의 까닭이다.
    fun approved(candidate: MergeCandidate, review: TaskFix, reason: String?, problems: List<RuleProblem>): String = write(
        "**판정: 병합 가능.** ${scopeOf(candidate)} 이 저장소에서는 ADE가 리뷰만 하므로 병합은 직접 진행해 주세요.",
        gradeOf(review),
        (listOfNotNull(reason) + problems.map { it.reason }.filterNot { it in reason.orEmpty() }).ifEmpty { null }?.let { "병합하기 전에 직접 확인해야 할 사항이 있습니다. ${it.joinToString(" ")}" },
        pullRequestWriter.quote(review.report),
    )

    // unused는 이 판정을 알리기 전에 최종 결정권자가 한 Approve다.
    fun returned(candidate: MergeCandidate, review: TaskFix, unused: Remark?): String = write(
        "${mention(candidate)}**판정: 수정 필요.** ${scopeOf(candidate)} ADE는 이 브랜치를 직접 수정하지 않습니다. 수정한 커밋을 push하면 CI가 통과한 뒤 다시 리뷰합니다. 지적이 잘못됐다면 `/ade` 뒤에 이유를 적은 댓글을 작성해 주세요. 같은 커밋을 다시 리뷰합니다.${if (candidate.mode == ReviewMode.MERGE) " $OVERRIDE" else ""}",
        unused?.let { "${pullRequestWriter.mention(listOf(it.author.login))}[Approve](${it.url})는 이 판정을 알리기 전에 남긴 것이라 병합 승인으로 처리하지 않았습니다. 현재 코드를 그대로 병합하려면 판정을 확인한 뒤 다시 Approve해 주세요." },
        gradeOf(review),
        pullRequestWriter.quote(review.report),
    )

    fun held(candidate: MergeCandidate, review: TaskFix): String = write(
        "**판정: 담당자 확인 필요.** ${scopeOf(candidate)} 결정한 내용을 `/ade` 뒤에 적어 댓글로 작성하면 그 내용을 반영해 다시 리뷰합니다.",
        gradeOf(review),
        pullRequestWriter.quote(review.report),
    )

    fun unfinished(review: TaskFix): String = write("**리뷰를 완료하지 못했습니다.** 다시 요청하려면 `/ade`로 시작하는 댓글을 작성해 주세요.", pullRequestWriter.quote(review.report))

    fun unread(reason: String): String = "**리뷰를 진행하지 못했습니다.** $reason"

    // 리뷰한 결과를 알리기 전에 사람이 병합한 PR에 남기는 글(LateVerdictReporter). 이미 병합됐으므로 병합할지 묻거나 고쳐 달라고 하지 않는다.
    // mergedHead는 병합될 때 PR의 마지막 commit이다. isFixed면 이 리뷰의 지적을 ADE가 고친 commit이 있고, isFollowed면 이 리뷰 뒤의 리뷰를 끝내지 못했거나 시작하지 못했다.
    fun afterMerge(task: Task, review: TaskFix, mergedHead: String?, isFixed: Boolean, isFollowed: Boolean): String {
        // 기준 branch를 합치기만 한 commit일 수도 있다. 그것도 리뷰한 코드는 아니다.
        val unreviewed: String? = mergedHead?.takeIf { it != review.headCommit }?.let { " 병합 시점의 마지막 커밋(${it.take(COMMIT_LENGTH)})은 리뷰한 커밋과 다릅니다. 그사이에 추가된 변경은 리뷰하지 않았습니다." }
        val baseBranch: String = (review.cause as? FixCause.MergeReview)?.baseBranch ?: task.baseBranch
        // 등급이 높아 넘긴 통과는 열린 PR에 알릴 때처럼 병합 가능으로 적는다(PullRequestWriter.mergeHeld). 등급은 아래에 따로 적는다.
        val verdict: String = when (review.result) {
            FixResult.RETURNED -> "**판정: 수정 필요.** ${if (isFixed) "ADE가 지적 사항을 수정한 커밋을 추가했지만 다시 리뷰하지는 못했습니다." else "지적 사항이 병합된 코드에 남아 있을 수 있습니다."} 확인한 뒤 필요하면 후속 PR로 수정해 주세요."
            FixResult.HELD -> "**판정: 담당자 확인 필요.** 병합된 코드에 담당자가 확인할 사항이 있습니다."
            else -> "**판정: 병합 가능.**"
        }
        return write(
            "**이 PR은 ADE가 리뷰 결과를 게시하기 전에 병합됐습니다.** 병합 전의 코드를 리뷰한 결과를 기록으로 남깁니다. ADE는 병합을 되돌리거나 코드를 수정하지 않습니다.",
            "`$baseBranch` 브랜치와 비교해 커밋 ${review.headCommit.take(COMMIT_LENGTH)}까지 리뷰했습니다.${unreviewed.orEmpty()}${if (isFollowed) " 이 리뷰 뒤에 다시 요청된 리뷰는 완료되지 않았습니다." else ""}",
            verdict,
            gradeOf(review),
            pullRequestWriter.quote(review.report),
        )
    }

    // 등급이나 깊은 리뷰였다는 것. 둘 다 없으면 없다.
    private fun gradeOf(review: TaskFix): String? = listOfNotNull(
        review.grade?.let { "변경 등급: ${it.description}" },
        (review.cause as? FixCause.MergeReview)?.deepFor?.let { "심층 리뷰를 ${if (review.isReviewUnfinished) "진행하려던" else "진행한"} 이유: $it" },
    ).joinToString("\n") { "- $it" }.ifEmpty { null }

    private fun shorten(report: String, length: Int): String = if (report.length <= length) report else report.cutTo(length) + "\n\n(내용이 길어 이후는 생략했습니다. 전체 내용은 ADE의 작업 화면에서 볼 수 있습니다.)"

    private fun write(vararg parts: String?): String = parts.filterNotNull().joinToString("\n\n")

    private fun scopeOf(candidate: MergeCandidate): String {
        val ci: String = if (candidate.pullRequest.ciStatus == null) "이 커밋에는 실행된 CI가 없어 코드만 검토했습니다." else "CI도 통과했습니다."
        return "`${candidate.task.baseBranch}` 브랜치와 비교해 커밋 ${candidate.head.take(COMMIT_LENGTH)}까지 리뷰했습니다. $ci"
    }

    // bot은 부르지 않는다. 부르면 답하느라 일을 새로 시작하는 bot이 있다.
    private fun mention(candidate: MergeCandidate): String = pullRequestWriter.mention(listOfNotNull(candidate.now.author?.takeUnless { candidate.now.isByBot }))

    companion object {
        // 밖에서 연 PR에 그것(notice)을 알린 댓글의 id.
        fun replyIdOf(task: Task, notice: String): String = Reply.idFor(replyKeyOf(task, notice))

        fun replyKeyOf(task: Task, notice: String): String = "verdict:${task.id.value}:$notice"

        // 고칠 것이 있다는 판정을 보고도 병합하는 법. 이것을 적은 판정 뒤에 한 Approve는 놓치지 않는다(OutsidePullRequestReviewer.returnToAuthor).
        const val OVERRIDE = "최종 결정권자가 Approve로 리뷰하면 현재 코드를 그대로 병합합니다."

        private const val FINAL = "현재는 다시 리뷰할 수 없습니다. 1번을 선택하면 이후에 달리는 다른 의견을 기다리지 않고 병합합니다."
        private const val WITHOUT_CI = "이 커밋에는 실행된 CI가 없습니다."
        private const val COMMIT_LENGTH = 7
        private const val MAX_REPORTS_LENGTH = 3000
        // 리뷰한 글마다 앞뒤에 붙는 말의 자리.
        private const val REPORT_MARGIN = 100
    }
}
