package com.ade.domain

import com.ade.ConditionalOnWorker
import com.ade.storage.ReplyRepository
import java.time.Duration
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Component

// ADE가 연 PR에 최종 결정권자가 남긴 Approve를 GitHub에서 읽는다. 밖에서 연 PR의 것은 OutsideTalkReader가 읽는다.
@Component
@ConditionalOnWorker
class MergeApprovalReader(
    private val pullRequestComments: PullRequestComments,
    private val replyRepository: ReplyRepository,
    private val decisionMakers: DecisionMakers,
    private val baseMerges: BaseMerges,
) {
    private val log: Logger = LoggerFactory.getLogger(javaClass)

    // 지금도 유효하고, 지금과 같은 변경을 보고 한 것만 돌려준다. 그 뒤에 기준 branch를 합치기만 했으면 같은 변경이다.
    fun read(candidate: MergeCandidate): MergeApproval? = with(candidate) {
        val talk: PullRequestTalk = pullRequestComments.read(repository, number)
        val decider: String = decisionMakers.find(projectId, repository, policy)
        val review: Remark = talk.verdicts.find { it.verdict == ReviewState.APPROVED && it.author.trusted && it.author.login.equals(decider, ignoreCase = true) } ?: return null
        if (!isSameChange(this, review)) return null
        MergeApproval(
            review,
            record = question?.takeIf { review.isAt(it.answer?.url) },
            notices = talk.remarks.filter { it.isFromServer && !it.writtenAt.isAfter(review.writtenAt) && replyRepository.contains(repository, number, it.body) },
        )
    }

    // commit을 받지 못했으면 승인이 없는 것으로 본다. 다음에 볼 때 다시 받는다.
    private fun isSameChange(candidate: MergeCandidate, review: Remark): Boolean {
        val commit: String = review.review?.commit ?: return false
        return candidate.isSameChange(review) || try {
            baseMerges.isOnlyBase(candidate.task, candidate.number, from = commit, to = candidate.head)
        } catch (e: GitHubUnavailableException) {
            throw e
        } catch (e: RuntimeException) {
            rethrowIfInterrupted(e)
            log.warn("Approve한 뒤의 커밋을 받지 못해 승인으로 보지 않는다: task={}, {}", candidate.task.id.value, e.toString())
            false
        }
    }
}

// 최종 결정권자가 ADE가 연 PR의 지금 변경에 남긴 Approve.
class MergeApproval(
    val review: Remark,
    // 이 Approve로 병합하기로 정하고 적어 둔 질문. 아직 적지 않았으면 없다.
    val record: Inquiry?,
    // Approve하기 전에 서버가 PR에 단 댓글.
    private val notices: List<Remark>,
) {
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
