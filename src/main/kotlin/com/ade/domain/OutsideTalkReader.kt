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
        val posted: List<Remark> = pullRequestComments.findAll(repository, number)
        val inquiries: List<Inquiry> = inquiryRepository.findAll(repository, number)
        // 판정만 하면 결정권자를 부르지 않는다. 운영자의 말만 따른다.
        val decider: String? = if (policy.outside == OutsideReview.MERGE) decisionMakers.find(projectId, repository, policy) else null
        fun mayDecide(author: IssueAuthor): Boolean = requestPolicy.accepts(author) || (author.trusted && author.login.equals(decider, ignoreCase = true))
        // 답을 기다리던 사람이 번호 없이 시킨 것도 답하려던 것이다. 서버는 답하는 법만 알리고 하지 않는다(IssueRequestSubmitter).
        fun isUnnumbered(remark: Remark): Boolean = remark.isRequest && inquiries.any { it.decider != null && it.mayBeAnsweredBy(remark.author.login) && it.isOpenAt(remark.writtenAt) }
        val all: List<SentAnswer> = posted.map { SentAnswer(it, InquiryRemark.of(it, inquiries)) }
        val heard: List<SentAnswer> = all.filter { !it.remark.isFromServer && (it.remark.author.trusted || it.remark.author.login == now.author) }
        val (answers: List<SentAnswer>, remarks: List<SentAnswer>) = heard.partition { it.answer != null || isUnnumbered(it.remark) }
        OutsideTalk(remarks.map { it.remark }, answers, heard.map { it.remark }.filter { mayDecide(it.author) }.toSet(), inquiries.filter { it.decider != null }, question, all)
    }
}

// 댓글 하나와, 그것을 질문의 답으로 읽은 것. 어느 질문의 답인지 적지 않았으면 answer가 없다.
class SentAnswer(val remark: Remark, val answer: InquiryRemark?) {
    val decision: MergeDecision = MergeDecision.of(InquiryRemark.textOf(remark))

    // 그 질문에 받은 답이 이것이거나 이것과 같다.
    fun isAccepted(inquiry: Inquiry): Boolean = answer is InquiryRemark.Closed && answer.isSame && answer.inquiry.id == inquiry.id
}

class OutsideTalk(
    // 질문의 답으로 쓴 것을 뺀 말. 쓴 차례대로다.
    private val remarks: List<Remark>,
    // 답으로 쓴 것 모두. 거둔 질문이나 없는 번호에 쓴 것, 번호 없이 글로 쓴 것도 든다.
    private val answers: List<SentAnswer>,
    // 운영자나 최종 결정권자의 말. PR을 올린 쪽은 AI일 수도 있어, 자기 PR을 두고 한 말만으로 사람이 정할 것을 정하지 못한다.
    private val decisive: Set<Remark>,
    // 이 PR을 병합할지 물은 것 모두. 물은 차례다.
    private val questions: List<Inquiry>,
    // 지금의 변경을 두고 물은 것.
    question: Inquiry?,
    // PR에 있는 댓글 모두.
    private val posted: List<SentAnswer>,
) {
    // 이 PR에서 마지막으로 받은 답.
    private val answered: Inquiry? = questions.filter { it.answer != null }.maxByOrNull { checkNotNull(it.answer).answeredAt }

    // 그 답을 쓴 댓글. 화면에서 답했거나 댓글을 지웠으면 없다. 저장소의 이름을 바꾸면 주소가 달라져 댓글의 번호만 견준다.
    private val source: SentAnswer? = answered?.answer?.let { findSource(it) }

    // 그 답을 한 때. 서버는 댓글을 쓰고 1분쯤 뒤에 읽는다. 그사이에 쓴 말을 놓치지 않게, GitHub에서 답했으면 그 댓글을 쓴 때다.
    private val lastAnsweredAt: Instant? = answered?.answer?.let { findWrittenAt(it) }

    // 운영자나 최종 결정권자가 답으로 썼지만 받지 않은 것 가운데, 받은 답과 뜻이 다른 마지막 것. 거둔 질문에 답했거나, 마음이 바뀌었거나, 번호를 틀렸거나 적지 않았다.
    // ADE는 질문마다 처음 온 답만 받는다. 그렇다고 병합하지 말라는 말을 지나치면 안 된다. 다음 답을 받을 때까지 남는다.
    val unheard: SentAnswer? = answers.lastOrNull { it.remark in decisive && isDifferent(it) && (lastAnsweredAt == null || it.remark.writtenAt.isAfter(lastAnsweredAt) || isOvertaken(it)) }

    // 번호로 답한 댓글을 나중에 고치거나 지웠다. 고쳐도 쓴 때는 그대로라 새로 쓴 것으로는 보이지 않는다. 글로 답한 것은 다듬었을 수 있어, 병합하지 않는다는 말로 바꿨을 때만 친다.
    val isAnswerEdited: Boolean = answered?.answer?.takeIf { it.url != null }?.let { if (MergeDecision.of(it) == MergeDecision.REVIEW) source?.decision == MergeDecision.DECLINE else source?.isAccepted(answered) != true } == true

    // 지금의 변경을 두고 받은 답을 한 때.
    val answeredAt: Instant? = lastAnsweredAt?.takeIf { question?.id == answered?.id }

    // 마지막으로 받은 답이 글이면 그것을 받은 때. 그 말을 넘겨 다시 리뷰해야 한다. 코드가 바뀐 뒤에도 남는다.
    val reviewAskedAt: Instant? = answered?.answer?.takeIf { MergeDecision.of(it) == MergeDecision.REVIEW }?.answeredAt

    // 마지막으로 받은 답이 병합하지 않는다는 것이었는지. 코드가 바뀐 뒤에도 남는다.
    val isDeclined: Boolean = answered?.answer?.let { MergeDecision.of(it) } == MergeDecision.DECLINE

    // 병합한다고 정한 뒤에 나왔으면 다시 보아야 하는 말. 정할 수 없는 사람이 답으로 쓴 것도 의견이다.
    private val opinions: List<Remark> = remarks + answers.filter { it.remark !in decisive && it.decision != MergeDecision.MERGE }.map { it.remark }

    fun findOpinions(since: Instant): List<Remark> = opinions.filter { it.writtenAt.isAfter(since) }

    // 운영자나 최종 결정권자가 그 뒤에 답하거나 시켰는지.
    fun isDecidedAfter(time: Instant): Boolean = questions.any { it.answer?.answeredAt?.isAfter(time) == true } || findDecisiveRequests(time).isNotEmpty()

    // 그 리뷰를 알리며 물은 것. 거둔 것도 든다.
    fun findQuestionsOn(review: TaskFix): List<Inquiry> = questions.filter { review.reviewKey in it.told }

    // 병합한다고 답했고 그 뜻이 그대로인 질문인지. 그 뒤에 병합한다는 것 말고 다르게 답했거나, 운영자나 결정권자가 "/ade"로 다시 보게 했으면 그 답으로 더 정하지 않는다. 결정권자를 바꿨어도 답할 때의 결정권자가 거둔 것은 거둔 것이다.
    fun isApproval(question: Inquiry): Boolean {
        val answer: InquiryAnswer = question.answer?.takeIf { MergeDecision.of(it) == MergeDecision.MERGE } ?: return false
        return questions.mapNotNull { it.answer }.none { it.answeredAt.isAfter(answer.answeredAt) && MergeDecision.of(it) != MergeDecision.MERGE } &&
            remarks.none { it.isRequest && it.writtenAt.isAfter(findWrittenAt(answer)) && (it in decisive || question.mayBeAnsweredBy(it.author.login)) }
    }

    // 운영자나 최종 결정권자가 그 뒤에 "/ade"로 시킨 것.
    fun findDecisiveRequests(since: Instant): List<Remark> = remarks.filter { it in decisive && it.isRequest && it.writtenAt.isAfter(since) }

    fun isDecisive(remark: Remark): Boolean = remark in decisive

    // since 뒤에 "/ade"로 시킨 것. 정할 수 있는 사람의 것이 먼저다.
    fun findRequest(since: Instant): Remark? {
        val requests: List<Remark> = remarks.filter { it.isRequest && it.writtenAt.isAfter(since) }
        return requests.lastOrNull { isDecisive(it) } ?: requests.lastOrNull()
    }

    private fun findSource(answer: InquiryAnswer): SentAnswer? = answer.url?.let { url -> posted.find { it.remark.url.substringAfterLast('#') == url.substringAfterLast('#') } }

    private fun findWrittenAt(answer: InquiryAnswer): Instant = findSource(answer)?.remark?.writtenAt?.coerceAtMost(answer.answeredAt) ?: answer.answeredAt

    // 서버가 그 댓글을 읽기 전에 다른 사람이 화면에서 먼저 답했다. 같은 사람이면 화면에서 한 것이 나중의 뜻이다.
    private fun isOvertaken(sent: SentAnswer): Boolean {
        val author: String = sent.remark.author.login
        return answered?.answer?.url == null && (sent.answer as? InquiryRemark.Closed)?.inquiry?.id == answered?.id && answered?.mayBeAnsweredBy(author) == true && !author.equals(answered.answer?.by, ignoreCase = true)
    }

    // 받은 답이 없으면 그대로 병합해도 되는 "1"만 같은 뜻이다.
    private fun isDifferent(sent: SentAnswer): Boolean {
        val answer: InquiryAnswer = answered?.answer ?: return sent.decision != MergeDecision.MERGE
        val last: MergeDecision = MergeDecision.of(answer)
        return sent.decision != last || (last == MergeDecision.REVIEW && InquiryRemark.textOf(sent.remark) != answer.text)
    }
}
