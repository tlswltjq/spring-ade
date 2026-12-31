package com.ade.domain

import java.time.Instant

// 밖에서 연 PR의 지금 변경을 리뷰한 것. 기준 branch를 합치기만 한 commit은 같은 변경이다(MergeCandidate.earlierHeads).
class OutsideReviews(
    candidate: MergeCandidate,
    val fixes: List<TaskFix>,
) {
    // 그만둔 것(DROPPED)은 하지 않은 것이다.
    private val all: List<TaskFix> = fixes.filter { it.cause is FixCause.MergeReview && it.result != FixResult.DROPPED }

    // 이 변경을 리뷰하려 한 것.
    private val seen: List<TaskFix> = all.filter { it.headCommit == candidate.head || it.headCommit in candidate.earlierHeads }

    // 그 가운데 지금의 기준 branch와 견준 것. 다른 branch와 견준 뒤에 되돌아왔으면 그전의 것도 쓰지 않는다. 그사이 기준 branch도 바뀌었고, PR의 마지막 댓글은 다른 판정이다.
    private val tried: List<TaskFix> = seen.takeLastWhile { (it.cause as FixCause.MergeReview).isAgainst(candidate.task) }

    val last: TaskFix? = tried.lastOrNull()
    val lastSeenAt: Instant? = seen.lastOrNull()?.createdAt
    val firstSeenAt: Instant? = seen.firstOrNull()?.createdAt

    // 리뷰어가 끝까지 읽은 마지막 리뷰. 다른 변경을 읽은 것도 든다.
    val lastRead: TaskFix? = all.lastOrNull { isRead(it) }

    // 리뷰어가 끝까지 읽은 리뷰마다, 댓글을 읽은 때.
    val readings: List<Instant> = all.filter { isRead(it) }.map { it.createdAt }

    // 리뷰어가 사람에게 넘긴 것. 고칠 것과 함께 높은 등급을 매긴 것도 든다. 올린 쪽이 고치지 않고 다시 시켜 낮은 등급을 받을 수 있다.
    val held: List<TaskFix> = tried.filter { it.isReviewHeld || (it.result == FixResult.RETURNED && it.grade?.needsPerson == true) }

    // 마지막으로 끝낸 리뷰가 고칠 것을 적었으면 그 리뷰. 다시 했지만 끝내지 못했으면 남아 있다.
    val findings: TaskFix? = tried.findOpenFindings()

    // 병합한다고 정할 사람이 꼭 읽어야 하는 리뷰. 고칠 것을 적은 것과, 통과시켰지만 등급을 알아볼 수 없는 것이다. 다시 한 리뷰를 끝내지 못했으면 남아 있다. 넘긴 것(held)은 이미 정했을 수 있어 따로 본다.
    val unsolved: List<TaskFix> = listOfNotNull(findings, tried.takeLastWhile { it.result == null || it.isReviewUnfinished }.lastOrNull { it.isReviewUngraded })

    // 이 변경을 통과시킨 리뷰. 깊은 리뷰를 끝내지 못했으면 그 앞의 첫 리뷰다.
    val passed: TaskFix? = (if (last?.isDeepReview == true && last.isReviewUnfinished) tried.lastOrNull { it.isReviewPassed } else last)?.takeIf { it.isReviewPassed }

    // 이 변경을 통과시키거나 사람에게 넘긴 뒤에 다른 commit이 통과하지 못했다. 되돌린 commit이면 그 까닭이 그대로 남아 있을 수 있다. 등급을 매기기 전의 통과도 다시 리뷰한다.
    val isOutdated: Boolean = last != null && (last.result == FixResult.APPROVED || last.isReviewHeld) &&
        ((last.result == FixResult.APPROVED && last.grade == null) || all.any { it.number > last.number && it !in seen && (it.isReviewHeld || it.result == FixResult.RETURNED) })

    // agent가 답하지 않은 것처럼 commit의 잘못이 아닐 수 있는 것만 한 번 더 한다. 첫 리뷰에서 깊은 리뷰로 넘어가도 이어 센다.
    val mayRepeat: Boolean = last?.isReviewRepeatable == true && tried.count { it.isReviewUnfinished } == 1

    // 이 변경을 끝까지 리뷰한 것이 있는지.
    val hasResult: Boolean = tried.any { isRead(it) }

    // 마지막 리뷰를 끝내지 못했거나 사람이 취소했다.
    val unfinished: TaskFix? = last?.takeIf { it.result == null || it.isReviewUnfinished }

    // 정할 수 있는 사람이 시킨 것이 아니면 더는 스스로 리뷰하지 않고 묻는다. 댓글에 저절로 답하는 agent와 끝없이 주고받지 않게 한다.
    val isExhausted: Boolean = seen.size >= MAX_REVIEWS
    val exhaustion: String = "같은 코드를 이미 ${seen.size}번 리뷰했습니다."

    // 그 리뷰가 매긴 등급을 이미 알리거나 정했는지 볼 때 함께 볼 리뷰. 같은 변경에 같거나 더 높은 등급을 매긴 것이다. 리뷰어가 스스로 넘긴 것은 등급이 같아도 까닭이 달라 없다.
    fun findSameGrade(review: TaskFix): List<TaskFix> = if (review.result == FixResult.HELD) emptyList() else held.filter { it.grade != null && it.grade >= checkNotNull(review.grade) }

    private fun isRead(review: TaskFix): Boolean = review.result != null && (!review.isReviewUnfinished || review.isReviewUngraded)

    companion object {
        private const val MAX_REVIEWS = 5
    }
}
