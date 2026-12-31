package com.ade.domain

import com.ade.ConditionalOnWorker
import com.ade.storage.AutoMergeRepository
import com.ade.storage.ReplyRepository
import com.ade.storage.RestorationRepository
import java.time.Instant
import org.springframework.stereotype.Component

// 최종 결정권자가 밖에서 연 PR에 한 Approve를 지금 병합한다는 답으로 받아도 되는지 본다.
@Component
@ConditionalOnWorker
class OutsideApprovalJudge(
    private val outsideChanges: OutsideChanges,
    private val autoMergeRepository: AutoMergeRepository,
    private val restorationRepository: RestorationRepository,
    private val replyRepository: ReplyRepository,
) {
    // 아직 답으로 받지 않은 Approve. 앞의 변경에 한 것일 수도 있다. 그 뒤에 누가 다시 정했으면 이것으로 더 정하지 않는다.
    fun findWaiting(talk: OutsideTalk): Remark? = talk.approval?.remark?.takeUnless { talk.isSettledAfter(it.writtenAt) || talk.isAnswer(it) }

    // 지금 병합하라는 뜻이 아닐 수 있는, 오래전의 Approve면 무엇을 하기 전에 한 것인지. 판정만 맡겼을 때 평소처럼 한 Approve로, 병합까지 맡기자마자 병합하지 않는다.
    fun findAge(candidate: MergeCandidate, approval: Remark): String? {
        fun isBefore(time: Instant?): Boolean = time?.isAfter(approval.writtenAt) == true
        return when {
            isBefore(restorationRepository.findLast()) -> "ADE를 백업에서 복원하기"
            isBefore(candidate.last?.closedAt) -> "PR을 닫았다가 다시 열기"
            isBefore(candidate.task.createdAt) -> "ADE가 이 PR을 확인하기"
            isBefore(autoMergeRepository.findPolicyChangedAt(candidate.projectId)) -> "프로젝트의 병합 설정을 변경하기"
            else -> null
        }
    }

    // 물을 것(asking)을 모두 알고 지금의 변경에 한 것인지. 리뷰어가 적은 것이나 다른 사람의 거절을 모르고 한 Approve로 병합하지 않는다.
    // 여기서 보는 것은 모두 물을 때 알리는 것(OutsideAsking.told)이어야 한다. 알리지 않은 것 때문에 막으면, 다시 Approve해도 끝없이 막는다.
    fun isInformed(candidate: MergeCandidate, reviews: OutsideReviews, talk: OutsideTalk, asking: OutsideAsking, approval: Remark): Boolean {
        // 받지 않는다고 알린 것은, 막던 이유가 나중에 사라져도 받지 않는다. 다시 정해 달라고 했다.
        if (!talk.isApprovalCurrent || findAge(candidate, approval) != null || talk.isRefused(approval) || isRefusedInVerdict(candidate, reviews, approval)) return false
        val time: Instant = approval.writtenAt
        val asked: List<Inquiry> = talk.findQuestionsUntil(time).filter { replyRepository.findSentAt(it)?.isAfter(time) == false }
        val told: Set<String> = asked.flatMap { it.told }.toSet()
        // 규칙과 등급은 PR만 보고도 정할 수 있어 묻기 전에 한 Approve도 받는다. 이 변경을 두고 이미 물었으면, 그때 알린 것보다 높은 등급이나 새로 걸린 규칙은 다시 묻는다.
        val isAsked: Boolean = asked.any { it.id == candidate.question?.id || reviews.firstSeenAt?.isBefore(it.askedAt) == true }
        fun isKnown(review: TaskFix): Boolean =
            review.reviewKey in told || (review.isReviewPassed && (!isAsked || reviews.findSameGrade(review).any { it.reviewKey in told })) || replyRepository.find(VerdictWriter.replyIdOf(candidate.task, review.reviewKey))?.sentAt?.isAfter(time) == false
        fun isKnown(sent: SentAnswer): Boolean = sent.key in told || (sent.remark.verdict != ReviewState.DISMISSED && sent.remark.writtenAt.isBefore(time))
        fun isKnown(problem: RuleProblem): Boolean = !isAsked || told.containsAll(problem.keys)
        return asking.reviews.all { isKnown(it) } && asking.refusals.all { isKnown(it) } && told.containsAll(asking.limitsOf(candidate)) && outsideChanges.findRuleProblems(candidate).all { isKnown(it) }
    }

    // 수정이 필요하다는 판정에, 병합 승인으로 처리하지 않았다고 적은 Approve인지(VerdictWriter.returned).
    private fun isRefusedInVerdict(candidate: MergeCandidate, reviews: OutsideReviews, approval: Remark): Boolean =
        reviews.fixes.any { review -> review.result == FixResult.RETURNED && replyRepository.find(VerdictWriter.replyIdOf(candidate.task, review.reviewKey))?.body?.contains(approval.url) == true }
}
