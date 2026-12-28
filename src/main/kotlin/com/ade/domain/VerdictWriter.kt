package com.ade.domain

import org.springframework.stereotype.Component

// 밖에서 연 PR의 판정을 알리는 댓글을 쓴다. 판정을 맨 앞에 두고, 리뷰한 에이전트의 글은 맨 뒤에 둔다. 닫지 않은 code block이 있어도 앞의 글이 가려지지 않는다.
@Component
class VerdictWriter(
    private val pullRequestWriter: PullRequestWriter,
) {
    // 규칙과 CI, 리뷰를 모두 통과해 ADE가 병합한다. PR만 보고도 왜 병합됐는지 알게 통과한 것을 모두 적는다.
    fun approvedToMerge(candidate: MergeCandidate, review: TaskFix, files: List<ChangedFile>): String = write(
        "**판정: 병합해도 된다.** ${scopeOf(candidate)} 차례가 되면 ADE가 병합한다. 병합하기 전에 댓글을 쓰면 그 말을 보고 다시 리뷰한다.",
        listOfNotNull(
            "GitHub CI",
            "`${(review.cause as FixCause.MergeReview).reviewer}`의 리뷰",
            review.grade?.let { "등급 ${it.description}" },
            "프로젝트의 규칙(바뀐 파일 ${files.size}개, ${files.sumOf { it.lines }}줄이고 사람이 보기로 한 파일은 없다)",
            review.cause.deepFor?.let { "한 번 더 한 깊은 리뷰. 그렇게 한 까닭: $it" },
        ).joinToString("\n", prefix = "통과한 것:\n") { "- $it" },
        pullRequestWriter.quote(review.report),
    )

    // 최종 결정권자에게 물을 것. 답은 MergeDecision으로 읽는다.
    // ruleProblem은 reason과 따로 규칙에 걸린 까닭이다. isFinal이면 다시 리뷰할 수 없다.
    fun question(candidate: MergeCandidate, reason: String, review: TaskFix?, ruleProblem: String?, isFinal: Boolean): InquiryContent = InquiryContent.of(
        "PR #${candidate.number}을 지금 코드로 병합할까요?",
        listOfNotNull(
            reason,
            // 뒤에서 잘리지 않게 리뷰한 글보다 앞에 둔다. 답한 뒤에 무엇을 알고 답했는지 여기서 찾는다(isAskedWith).
            ruleProblem?.takeUnless { it in reason }?.let { "프로젝트의 규칙에도 걸렸습니다. $it" },
            FINAL.takeIf { isFinal },
            "`${candidate.task.baseBranch}`에 견주어 커밋 ${candidate.head.take(COMMIT_LENGTH)}까지 보았습니다.${if (candidate.pullRequest.ciStatus == null) " $WITHOUT_CI" else " CI는 통과했습니다."}",
            review?.let { gradeOf(it) },
            review?.report?.let { "$REPORT\n\n${if (it.length <= MAX_REPORT_LENGTH) it else it.cutTo(MAX_REPORT_LENGTH) + "\n\n(길어서 뒤는 뺐습니다. ADE의 작업 화면에 모두 있습니다.)"}" },
        ).joinToString("\n\n"),
        listOf(MergeDecision.MERGE_OPTION, MergeDecision.DECLINE_OPTION),
        reason = "1번이면 병합합니다. 기준 브랜치가 앞서 있으면 합치고 CI를 다시 확인한 뒤에 합니다. 2번이면 새 커밋을 기다립니다. " +
            "글로 답하면 그 말을 리뷰어에게 넘겨 다시 리뷰하고, 사람이 정할 것이 남아 있으면 또 묻습니다. 새 커밋이 올라오면 1번과 2번은 쓰지 않고 새로 봅니다.",
    )

    // 규칙에 걸린 그 까닭을 알고 답했는지.
    fun isAskedWith(question: Inquiry, ruleProblem: String): Boolean = ruleProblem in reasonOf(question)

    // 그 등급이나 더 높은 등급을 알고 답했는지.
    fun isAskedWith(question: Inquiry, grade: MergeGrade): Boolean = reasonOf(question).let { reason -> MergeGrade.entries.any { it >= grade && it.description in reason } }

    // 물은 글에서 ADE가 적은 부분. 뒤에 붙인 리뷰에는 PR에서 옮긴 글이 섞여 있을 수 있다.
    private fun reasonOf(question: Inquiry): String = question.content.background.orEmpty().substringBefore(REPORT)

    // 답한 뒤에 달리는 다른 사람의 의견을 기다리지 않는다고 알렸는지.
    fun isFinal(question: Inquiry): Boolean = question.content.background?.contains(FINAL) == true

    // CI가 없는 것을 알고 답했는지.
    fun isAskedWithoutCi(question: Inquiry): Boolean = question.content.background?.contains(WITHOUT_CI) == true

    // 정한 대로 병합하지 못하고 있다.
    fun blocked(decider: String, reason: String): String = "${pullRequestWriter.mention(listOf(decider))}**병합해도 되지만 아직 하지 못했다.** $reason 풀리면 이어서 병합한다."

    // problems는 자동 병합의 규칙으로는 사람이 볼 PR인 까닭이다.
    fun approved(candidate: MergeCandidate, review: TaskFix, problems: List<String>): String = write(
        "**판정: 병합해도 된다.** ${scopeOf(candidate)} 판정만 하고, 병합은 사람이 한다.",
        gradeOf(review),
        problems.joinToString(" ").ifEmpty { null }?.let { "병합하기 전에 직접 볼 것이 있다. $it" },
        pullRequestWriter.quote(review.report),
    )

    fun returned(candidate: MergeCandidate, review: TaskFix): String = write(
        "${mention(candidate)}**판정: 고칠 것이 있다.** ${scopeOf(candidate)} ADE는 이 브랜치를 고치지 않는다. 고쳐서 push하면 CI가 통과한 뒤 다시 본다. 지적이 틀렸으면 `/ade` 뒤에 까닭을 적은 댓글을 쓴다. 그러면 같은 커밋을 다시 본다.",
        gradeOf(review),
        pullRequestWriter.quote(review.report),
    )

    fun held(candidate: MergeCandidate, review: TaskFix): String = write(
        "**판정: 사람이 정해야 한다.** ${scopeOf(candidate)} 다시 보게 하려면 `/ade` 뒤에 정한 것을 적은 댓글을 쓴다.",
        gradeOf(review),
        pullRequestWriter.quote(review.report),
    )

    fun unfinished(review: TaskFix): String = write("**판정하지 못했다.** 다시 하려면 `/ade`로 시작하는 댓글을 쓴다.", pullRequestWriter.quote(review.report))

    fun unread(reason: String): String = "**판정하지 못했다.** $reason"

    // 등급이나 깊은 리뷰였다는 것. 둘 다 없으면 없다.
    private fun gradeOf(review: TaskFix): String? = listOfNotNull(
        review.grade?.let { "등급: ${it.description}" },
        (review.cause as? FixCause.MergeReview)?.deepFor?.let { "깊은 리뷰까지 했다. 그렇게 한 까닭: $it" },
    ).joinToString("\n") { "- $it" }.ifEmpty { null }

    private fun write(vararg parts: String?): String = parts.filterNotNull().joinToString("\n\n")

    private fun scopeOf(candidate: MergeCandidate): String {
        val ci: String = if (candidate.pullRequest.ciStatus == null) "이 커밋에는 CI가 돌지 않아 코드만 읽었다." else "CI를 통과한 커밋이다."
        return "`${candidate.task.baseBranch}`에 견주어 커밋 ${candidate.head.take(COMMIT_LENGTH)}까지 보았다. $ci"
    }

    // bot은 부르지 않는다. 부르면 답하느라 일을 새로 시작하는 bot이 있다.
    private fun mention(candidate: MergeCandidate): String = pullRequestWriter.mention(listOfNotNull(candidate.now.author?.takeUnless { candidate.now.isByBot }))

    companion object {
        private const val FINAL = "지금은 다시 리뷰할 수 없어, 1번으로 답하면 그 뒤에 달리는 다른 사람의 의견을 기다리지 않고 병합합니다."
        private const val WITHOUT_CI = "이 커밋에는 CI가 돌지 않았습니다."
        private const val REPORT = "리뷰한 에이전트가 쓴 글:"
        private const val COMMIT_LENGTH = 7
        private const val MAX_REPORT_LENGTH = 3000
    }
}
