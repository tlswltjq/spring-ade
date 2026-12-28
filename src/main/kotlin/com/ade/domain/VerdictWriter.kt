package com.ade.domain

import org.springframework.stereotype.Component

// 밖에서 연 PR의 판정을 알리는 댓글을 쓴다. 판정을 맨 앞에 두고, 리뷰한 에이전트의 글은 맨 뒤에 둔다. 닫지 않은 code block이 있어도 앞의 글이 가려지지 않는다.
@Component
class VerdictWriter(
    private val pullRequestWriter: PullRequestWriter,
) {
    // ruleProblem은 자동 병합의 규칙으로는 사람이 볼 PR인 까닭이다.
    fun approved(candidate: MergeCandidate, review: TaskFix, ruleProblem: String?): String = write(
        "**판정: 병합해도 된다.** ${scopeOf(candidate)} 판정만 하고, 병합은 사람이 한다.",
        ruleProblem?.let { "병합하기 전에 직접 볼 것이 있다. $it" },
        pullRequestWriter.quote(review.report),
    )

    fun returned(candidate: MergeCandidate, review: TaskFix): String = write(
        "${mention(candidate)}**판정: 고칠 것이 있다.** ${scopeOf(candidate)} ADE는 이 브랜치를 고치지 않는다. 고쳐서 push하면 CI가 통과한 뒤 다시 본다. 지적이 틀렸으면 `/ade` 뒤에 까닭을 적은 댓글을 쓴다. 그러면 같은 커밋을 다시 본다.",
        pullRequestWriter.quote(review.report),
    )

    fun held(candidate: MergeCandidate, review: TaskFix): String = write(
        "**판정: 사람이 정해야 한다.** ${scopeOf(candidate)} 다시 보게 하려면 `/ade` 뒤에 정한 것을 적은 댓글을 쓴다.",
        pullRequestWriter.quote(review.report),
    )

    fun unfinished(review: TaskFix): String = write("**판정하지 못했다.** 다시 하려면 `/ade`로 시작하는 댓글을 쓴다.", pullRequestWriter.quote(review.report))

    fun unread(reason: String): String = "**판정하지 못했다.** $reason"

    private fun write(vararg parts: String?): String = parts.filterNotNull().joinToString("\n\n")

    private fun scopeOf(candidate: MergeCandidate): String {
        val ci: String = if (candidate.pullRequest.ciStatus == null) "이 커밋에는 CI가 돌지 않아 코드만 읽었다." else "CI를 통과한 커밋이다."
        return "`${candidate.task.baseBranch}`에 견주어 커밋 ${candidate.head.take(COMMIT_LENGTH)}까지 보았다. $ci"
    }

    // bot은 부르지 않는다. 부르면 답하느라 일을 새로 시작하는 bot이 있다.
    private fun mention(candidate: MergeCandidate): String = pullRequestWriter.mention(listOfNotNull(candidate.now.author?.takeUnless { candidate.now.isByBot }))

    companion object {
        private const val COMMIT_LENGTH = 7
    }
}
