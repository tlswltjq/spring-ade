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
                ?: mergeSender.merge(this, pullRequestWriter.outsideMergeMessage(task, (review?.cause as? FixCause.MergeReview)?.reviewer, decision), decision) { it.outside == OutsideReview.MERGE && it.version == policy.version }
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
    // 규칙에 걸린 것은 언제나 함께 알린다.
    fun ask(candidate: MergeCandidate, asking: OutsideAsking): OutsideStep = with(candidate) {
        val decider: String = deciderOf(this)
        val problems: List<RuleProblem> = outsideChanges.findRuleProblems(this)
        val reason: String? = listOfNotNull(asking.reason, asking.heldReason).joinToString(" ").ifEmpty { null }
        val status = "${reason ?: problems.describe()} 최종 결정권자(`$decider`)에게 PR에서 병합 승인을 요청했습니다."
        val open: Inquiry? = question?.takeIf { it.isOpen && !asking.isNew && it.decider.equals(decider, ignoreCase = true) }
        val isAsked: Boolean = open != null && (last?.policyVersion == policy.version || (open.told.containsAll(problems.flatMap { it.keys }) && (asking.reason == null || open.content.background?.startsWith(asking.reason) == true)))
        val told: Set<String> = problems.flatMap { it.keys }.toSet() + (asking.held + asking.shown).map { it.reviewKey } + asking.refusals.map { it.key } + listOfNotNull(FINAL.takeIf { asking.isFinal }, WITHOUT_CI.takeIf { pullRequest.ciStatus == null })
        OutsideStep(
            AutoMergeStatus.HELD, status, "question $change",
            question = if (isAsked) null else InquiryDraft(
                InquirySubject.OfTask(task.id), repository, number, verdictWriter.question(this, listOfNotNull(reason, asking.note).joinToString(" ").ifEmpty { null }, asking.shown, problems, asking.isFinal),
                decider = decider, told = told, guide = pullRequestWriter.reviewGuide(decider, now.author),
            ),
        )
    }

    // PR만 보아서는 알기 어려운 것을 모두 알렸는지. CI가 없는 것과, 다시 리뷰할 수 없는 것이다. told는 앞에서 물으며 알린 것이다.
    fun isTold(candidate: MergeCandidate, asking: OutsideAsking, told: Set<String>): Boolean = (!asking.isFinal || FINAL in told) && (candidate.pullRequest.ciStatus != null || WITHOUT_CI in told)

    // 병합한다고 답한 사람이 물을 때 듣지 못한 것. 그 뒤에 규칙을 바꿨거나 CI가 사라졌다.
    fun findNews(candidate: MergeCandidate, decision: Inquiry): String? {
        if (candidate.pullRequest.ciStatus == null && WITHOUT_CI !in decision.told) return "${decision.id.label}의 답변 이후 올라온 커밋에는 실행된 CI가 없습니다."
        val problems: List<RuleProblem> = outsideChanges.findRuleProblems(candidate).filterNot { decision.told.containsAll(it.keys) }
        return if (problems.isEmpty()) null else "${decision.id.label}의 답변 이후 자동 병합 규칙을 벗어난 항목이 새로 확인됐습니다. ${problems.describe()}"
    }

    // 답한 뒤에 달리는 다른 사람의 의견을 기다리지 않는다고 알리고 받은 답인지.
    fun isFinal(decision: Inquiry): Boolean = FINAL in decision.told

    private fun deciderOf(candidate: MergeCandidate): String = with(candidate) { decisionMakers.find(projectId, repository, policy) }

    companion object {
        // Inquiry.told에 규칙에 걸린 것(RuleProblem.keys), 보인 리뷰(TaskFix.reviewKey)와 함께 적는다.
        private const val FINAL = "final"
        private const val WITHOUT_CI = "without-ci"
    }
}

// 최종 결정권자에게 병합할지 물으며 알릴 것. 규칙에 걸린 것은 따로 본다.
class OutsideAsking(
    // 규칙에 걸렸거나 리뷰어가 넘긴 것뿐이면 없다.
    val reason: String?,
    // 리뷰어가 넘겼거나 높은 등급을 매겼는데 아직 정하지 않은 리뷰와, 그것을 알리는 말. 없으면 비어 있다.
    val held: List<TaskFix>,
    val heldReason: String?,
    // 글까지 보일 리뷰. 리뷰하지 못했으면 비어 있다.
    val shown: List<TaskFix>,
    // reason에 함께 적은, 답으로 받지 않은 말들.
    val refusals: List<SentAnswer>,
    // held 가운데 열린 질문에 없는 것이 있다.
    val isNew: Boolean,
    // 다시 리뷰할 수 없다.
    val isFinal: Boolean,
    // 묻는 이유는 아니지만 함께 알릴 것.
    val note: String? = null,
)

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
    // GitHub의 리뷰로 받은 답. question이 있으면 그것을, 없으면 앞에서 물어 기다리던 것을 두고 답한 것이다.
    val answer: ReviewAnswer? = null,
) {
    fun answering(answer: ReviewAnswer) = OutsideStep(status, reason, notice, comment, question, forgetsQuestion, startsOver, answer)

    fun startingOver() = OutsideStep(status, reason, notice, comment, question, forgetsQuestion = true, startsOver = true)
}

// 최종 결정권자가 Approve나 Request changes로 리뷰해 병합할지 정한 것.
class ReviewAnswer(decision: MergeDecision, review: Remark) {
    val choice = InquiryChoice.Option(if (decision == MergeDecision.MERGE) 1 else 2)
    val by: String = review.author.login
    val url: String = review.url
}
