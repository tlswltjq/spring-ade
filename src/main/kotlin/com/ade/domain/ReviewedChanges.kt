package com.ade.domain

import com.ade.ConditionalOnWorker
import org.springframework.stereotype.Component

// PR의 commit 둘이나, 리뷰한 commit과 지금의 commit이 같은 변경인지 가린다. 그 뒤에 기준 branch를 합치기만 했으면 같은 변경이다.
@Component
@ConditionalOnWorker
class ReviewedChanges(
    private val baseMerges: BaseMerges,
) {
    // GitHub의 리뷰가 지금의 변경을 보고 한 것인지. commit을 받지 못하면 CommitUnreadableException이다.
    fun isCurrent(candidate: MergeCandidate, review: Remark): Boolean {
        val commit: String = review.review?.commit ?: return false
        return candidate.isSameChange(review) || isOnlyBase(candidate.task, candidate.number, from = commit, to = candidate.head)
    }

    // from에 기준 branch를 합치기만 하면 to인지(BaseMerges.isOnlyBase). 다른 변경으로 보면 받은 답을 버리므로, commit을 받지 못하면 답하지 않고 CommitUnreadableException을 던진다.
    fun isOnlyBase(task: Task, number: Int, from: String, to: String): Boolean = try {
        baseMerges.isOnlyBase(task, number, from, to)
    } catch (e: GitHubUnavailableException) {
        throw e
    } catch (e: RuntimeException) {
        rethrowIfInterrupted(e)
        throw CommitUnreadableException(e)
    }
}

// PR의 새 commit이나 기준 branch를 받지 못했다. 나중에 다시 한다.
class CommitUnreadableException(cause: RuntimeException) : RuntimeException("PR의 commit을 받지 못했다: $cause", cause)
