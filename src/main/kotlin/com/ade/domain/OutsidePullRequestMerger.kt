package com.ade.domain

import com.ade.ConditionalOnWorker
import com.ade.storage.AutoMergeRepository
import org.springframework.stereotype.Component

// 판정이 끝난 밖에서 연 PR을 병합하거나, 병합할지 최종 결정권자에게 PR에서 묻는다. 무엇을 할지는 OutsidePullRequestReviewer가 정한 뒤에 부르고, 돌려준 것도 거기서 저장한다.
// 리뷰는 앞의 commit에서 한 것을 그대로 쓴다. 기준 branch를 합치기만 한 commit에서는 CI만 다시 본다.
@Component
@ConditionalOnWorker
class OutsidePullRequestMerger(
    private val autoMergeJudge: AutoMergeJudge,
    private val mergeSender: MergeSender,
    private val autoMergeRepository: AutoMergeRepository,
    private val outsideChanges: OutsideChanges,
    private val pullRequestWriter: PullRequestWriter,
    private val verdictWriter: VerdictWriter,
    private val decisionMakers: DecisionMakers,
) {
    // 병합해도 된다고 정한 PR을 한 걸음 옮긴다. ADE가 연 PR과 함께 프로젝트마다 하나씩 한다. 바꿀 것이 없으면 null이다.
    // review는 이 변경의 마지막 리뷰다. decision은 최종 결정권자가 병합한다고 답한 질문이다. 묻지 않고 병합하는 것이면 없다.
    fun merge(candidate: MergeCandidate, review: TaskFix?, decision: Inquiry?): OutsideStep? = with(candidate) {
        val obstacle: MergeObstacle? = autoMergeJudge.findGitHubProblem(this) ?: run {
            if (autoMergeRepository.hasOtherActive(projectId, task.id)) return@run MergeObstacle.Wait(AutoMergeState.MERGE_NEXT, first = false)
            val base: BaseComparison = autoMergeJudge.compareToBase(this)
            // CI가 없으면 합쳐도 새로 알 수 있는 것이 없다. 충돌하지 않는 것은 GitHub가 보았다.
            if (base.behind > 0 && pullRequest.ciStatus != null) return@run mergeSender.updateBranch(this)
            autoMergeJudge.findBaseProblem(this, base)
                ?: mergeSender.merge(this, pullRequestWriter.outsideMergeMessage(task, (review?.cause as? FixCause.MergeReview)?.reviewer, decision)) { it.outside == OutsideReview.MERGE && it.version == policy.version }
        }
        when (obstacle) {
            null -> null
            // 묻지 않고 병합하는 것이면, 규칙이 잠시 달랐을 때 물은 것은 거둔다.
            is MergeObstacle.Wait -> OutsideStep(if (obstacle.first) AutoMergeStatus.ACTIVE else AutoMergeStatus.WAITING, obstacle.reason, last?.notified, forgetsQuestion = decision == null)
            // 답해서 풀리는 것이 아니라 묻지 않고 알린다.
            is MergeObstacle.Hold -> OutsideStep(AutoMergeStatus.HELD, obstacle.reason, mergeSender.noticeOf(this, obstacle), verdictWriter.blocked(deciderOf(this), obstacle.reason), forgetsQuestion = decision == null)
        }
    }

    // 사람이 정할 것이다. 같은 변경에 물은 것이 열려 있으면 답을 기다린다. 그사이 규칙을 바꿔 까닭이 달라졌으면 새로 묻는다. PR에 단 질문은 고치지 않아, 두면 답하는 사람이 까닭을 모른다.
    // review는 함께 보일 리뷰고, 리뷰하지 못했으면 없다. isNew면 열린 질문에 없는 것을 알리려는 것이다. isFinal이면 다시 리뷰할 수 없다.
    fun ask(candidate: MergeCandidate, reason: String, review: TaskFix?, isNew: Boolean, isFinal: Boolean): OutsideStep = with(candidate) {
        val decider: String = deciderOf(this)
        val told = "$reason 최종 결정권자(`$decider`)에게 병합할지 PR에서 물었습니다."
        val open: Inquiry? = question?.takeIf { it.isOpen && !isNew && it.decider.equals(decider, ignoreCase = true) }
        if (open != null && last?.policyVersion == policy.version) return OutsideStep(AutoMergeStatus.HELD, told, noticeOf(this))
        // 규칙에도 걸렸으면 함께 알린다. 답한 사람이 모르는 것을 병합하지 않는다.
        val ruleProblem: String? = outsideChanges.findRuleProblem(this)
        if (open != null && open.content.background?.startsWith(reason) == true && ruleProblem?.let { verdictWriter.isAskedWith(open, it) } != false) return OutsideStep(AutoMergeStatus.HELD, told, noticeOf(this))
        OutsideStep(AutoMergeStatus.HELD, told, noticeOf(this), question = InquiryDraft(InquirySubject.OfTask(task.id), repository, number, verdictWriter.question(this, reason, review, ruleProblem, isFinal), decider = decider))
    }

    private fun noticeOf(candidate: MergeCandidate): String = "question ${candidate.change}"

    private fun deciderOf(candidate: MergeCandidate): String = with(candidate) { decisionMakers.find(projectId, repository, policy) }
}

// 밖에서 연 PR을 보고 정한 한 걸음.
class OutsideStep(
    val status: AutoMergeStatus,
    // 왜 그 상태인지. 화면에 보인다.
    val reason: String,
    // PR에 알린 것을 가리는 값. 알릴 것이 없으면 없다.
    val notice: String? = null,
    // PR에 달 댓글. 같은 notice로는 한 번만 단다.
    val comment: String? = null,
    // 새로 물을 것.
    val question: InquiryDraft? = null,
    // 앞에서 물은 것과 받은 답을 더는 쓰지 않는다. 다시 리뷰하면 그렇다.
    val forgetsQuestion: Boolean = false,
    // 지금의 commit을 새 변경으로 본다. 앞의 commit에서 한 리뷰와 받은 답을 더는 쓰지 않는다.
    val startsOver: Boolean = false,
) {
    fun startingOver() = OutsideStep(status, reason, notice, comment, question, forgetsQuestion = true, startsOver = true)
}
