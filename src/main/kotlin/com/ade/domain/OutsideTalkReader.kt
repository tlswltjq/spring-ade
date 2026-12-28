package com.ade.domain

import com.ade.ConditionalOnWorker
import com.ade.storage.InquiryRepository
import java.time.Instant
import org.springframework.stereotype.Component

// 밖에서 연 PR에서 오간 말을 GitHub에서 읽고, 누가 정할 수 있는 사람인지 가린다.
@Component
@ConditionalOnWorker
class OutsideTalkReader(
    private val pullRequestComments: PullRequestComments,
    private val inquiryRepository: InquiryRepository,
    private val requestPolicy: RequestPolicy,
    private val decisionMakers: DecisionMakers,
) {
    // 저장소에 권한이 있는 사람과 PR을 올린 쪽의 것만 본다. 올린 쪽은 저장소에 쓸 수 있는 bot일 수도 있어 이름으로 가린다.
    // 질문은 댓글을 읽은 뒤에 읽는다(InquiryRemark).
    fun read(candidate: MergeCandidate): OutsideTalk = with(candidate) {
        val remarks: List<Remark> = pullRequestComments.findAll(repository, number).filter { !it.isFromServer && (it.author.trusted || it.author.login == now.author) }
        val inquiries: List<Inquiry> = inquiryRepository.findAll(repository, number)
        // 판정만 하면 결정권자를 부르지 않는다. 운영자의 말만 따른다.
        val decider: String? = if (policy.outside == OutsideReview.MERGE) decisionMakers.find(projectId, repository, policy) else null
        fun mayDecide(author: IssueAuthor): Boolean = requestPolicy.accepts(author) || (author.trusted && author.login.equals(decider, ignoreCase = true))
        val read: List<Pair<Remark, InquiryRemark?>> = remarks.map { it to InquiryRemark.of(it, inquiries) }
        val others: List<Remark> = read.filter { it.second == null }.map { it.first }
        OutsideTalk(others, others.filter { mayDecide(it.author) }.toSet(), inquiries.filter { it.decider != null }, question, read.mapNotNull { (remark, answer) -> (answer as? InquiryRemark.Closed)?.let { remark to it } })
    }
}

class OutsideTalk(
    // 물은 것에 답한 것을 뺀 말. 쓴 차례대로다.
    val remarks: List<Remark>,
    // 그 가운데 운영자나 최종 결정권자의 말. PR을 올린 쪽은 AI일 수도 있어, 자기 PR을 두고 한 말만으로 사람이 정할 것을 정하지 못한다.
    private val decisive: Set<Remark>,
    // 이 PR을 병합할지 물은 것 모두. 물은 차례다.
    private val questions: List<Inquiry>,
    // 지금의 변경을 두고 물은 것.
    private val question: Inquiry?,
    // 닫힌 질문에 GitHub에서 쓴 답 모두.
    answers: List<Pair<Remark, InquiryRemark.Closed>>,
) {
    // 그 질문에 최종 결정권자가 쓴 것.
    private val closed: List<Pair<Remark, InquiryRemark.Closed>> = answers.filter { (remark, answer) -> answer.inquiry.id == question?.id && answer.inquiry.mayBeAnsweredBy(remark.author.login) }

    // 그 질문에 답한 때. 서버는 댓글을 쓰고 1분쯤 뒤에 읽는다. 그사이에 쓴 말을 놓치지 않게, GitHub에서 답했으면 그 댓글을 쓴 때다.
    val answeredAt: Instant? = question?.answer?.let { answer -> closed.firstOrNull { it.second.isSame && it.first.author.login.equals(answer.by, ignoreCase = true) }?.first?.writtenAt?.coerceAtMost(answer.answeredAt) ?: answer.answeredAt }

    // 답은 처음 것만 받는데, 받은 뒤에 다른 답을 또 썼다. 마음이 바뀐 것이다.
    val isAnswerChanged: Boolean = answeredAt != null && closed.any { !it.second.isSame && it.first.writtenAt.isAfter(answeredAt) }

    // 마지막으로 받은 답이 병합하지 않는다는 것이었는지. 코드가 바뀐 뒤에도 남는다.
    val isDeclined: Boolean = questions.mapNotNull { it.answer }.maxByOrNull { it.answeredAt }?.let { MergeDecision.of(it) } == MergeDecision.DECLINE

    // 운영자나 최종 결정권자가 마지막으로 답하거나 시킨 때.
    val decidedAt: Instant? = (questions.mapNotNull { it.answer?.answeredAt } + decisive.filter { it.isRequest }.map { it.writtenAt }).maxOrNull()

    fun isDecisive(remark: Remark): Boolean = remark in decisive

    // since 뒤에 "/ade"로 시킨 것. 정할 수 있는 사람의 것이 먼저다. 열린 질문의 답을 줄 사람이 번호 없이 쓴 것은 답하는 법을 알리므로(IssueRequestSubmitter) 시킨 것이 아니다.
    fun findRequest(since: Instant): Remark? {
        val requests: List<Remark> = remarks.filter { it.isRequest && it.writtenAt.isAfter(since) && !(question?.isOpen == true && question.mayBeAnsweredBy(it.author.login) && !question.askedAt.isAfter(it.writtenAt)) }
        return requests.lastOrNull { isDecisive(it) } ?: requests.lastOrNull()
    }
}
