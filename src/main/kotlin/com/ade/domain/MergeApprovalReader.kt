package com.ade.domain

import com.ade.ConditionalOnWorker
import com.ade.storage.ReplyRepository
import java.time.Duration
import org.springframework.stereotype.Component

// ADE가 연 PR에 최종 결정권자가 남긴 Approve를 GitHub에서 읽는다. 밖에서 연 PR의 것은 OutsideTalkReader가 읽는다.
@Component
@ConditionalOnWorker
class MergeApprovalReader(
    private val pullRequestComments: PullRequestComments,
    private val replyRepository: ReplyRepository,
    private val decisionMakers: DecisionMakers,
    private val reviewedChanges: ReviewedChanges,
) {
    // 지금도 유효한 Approve. 앞의 변경에 한 것일 수도 있다(MergeApproval.isCurrent).
    fun read(candidate: MergeCandidate): MergeApproval? = with(candidate) {
        val talk: PullRequestTalk = pullRequestComments.read(repository, number)
        val decider: String = decisionMakers.find(projectId, repository, policy)
        fun isApproval(remark: Remark): Boolean = remark.verdict == ReviewState.APPROVED && remark.author.trusted && remark.author.login.equals(decider, ignoreCase = true)
        val review: Remark = talk.verdicts.find { isApproval(it) } ?: return null
        // Approve한 뒤에 기준 branch를 합친 commit에 다시 Approve했을 수 있다. 앞의 것도 유효하다.
        val approvals: List<Remark> = talk.reviews.filter { isApproval(it) }
        val recorded: Remark? = question?.answer?.url?.let { url -> approvals.find { it.isAt(url) } }
        MergeApproval(
            review,
            isCurrent = reviewedChanges.isCurrent(this, review),
            isRecorded = recorded != null && reviewedChanges.isCurrent(this, recorded),
            findCommits = { approvals.distinctBy { it.review?.commit }.filter { reviewedChanges.isCurrent(this, it) }.mapNotNull { it.review?.commit }.toSet() },
            notices = talk.remarks.filter { it.isFromServer && !it.writtenAt.isAfter(review.writtenAt) && replyRepository.contains(repository, number, it.body) },
        )
    }
}

// 최종 결정권자가 ADE가 연 PR에 남긴 Approve.
class MergeApproval(
    val review: Remark,
    // 지금의 변경을 보고 한 것인지. 그 뒤에 기준 branch를 합치기만 했으면 같은 변경이다.
    val isCurrent: Boolean,
    // 병합하기로 정하고 적어 둔 Approve(MergeCandidate.question)가 지금도 유효한지. 아직 적지 않았으면 아니다.
    val isRecorded: Boolean,
    // Approve하기 전에 서버가 PR에 단 댓글.
    private val notices: List<Remark>,
    private val findCommits: () -> Set<String>,
) {
    // 그 사람이 지금의 변경에 Approve한 commit. 기준 branch를 합칠 때마다 Approve했으면 여럿이다.
    val commits: Set<String> by lazy { findCommits() }

    // 그 이유로 병합하지 않은 것을 Approve가 푸는지.
    fun settles(hold: MergeObstacle.Hold): Boolean = when (hold.approval) {
        ApprovalScope.NONE -> false
        ApprovalScope.ANYTIME -> true
        ApprovalScope.AFTER_NOTICE -> notices.any { hold.reason in it.body && (hold.since == null || !it.writtenAt.isBefore(hold.since.minus(SKEW))) }
    }

    companion object {
        // 댓글을 쓴 때는 GitHub의 시계고 since는 이 컴퓨터의 시계라 조금 겹쳐 본다.
        private val SKEW: Duration = Duration.ofMinutes(1)
    }
}

// 사람에게 넘긴 PR을 최종 결정권자의 Approve로 병합할 수 있는지.
enum class ApprovalScope {
    // 병합할 수 없거나, 승인과 상관없이 먼저 풀어야 한다. 예: 충돌, CI 실패.
    NONE,

    // PR만 보고도 정할 수 있다. 알리기 전에 한 Approve도 받는다. 예: 보호 경로, 변경 등급.
    ANYTIME,

    // 서버가 PR에 알린 뒤에 한 Approve만 받는다. 예: 리뷰어가 적은 문제.
    AFTER_NOTICE,
}
