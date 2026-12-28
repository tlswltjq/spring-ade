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
        val all: List<Remark> = pullRequestComments.findAll(repository, number).filter { !it.isFromServer && (it.author.trusted || it.author.login == now.author) }
        val inquiries: List<Inquiry> = inquiryRepository.findAll(repository, number)
        // 판정만 하면 결정권자를 부르지 않는다. 운영자의 말만 따른다.
        val decider: String? = if (policy.outside == OutsideReview.MERGE) decisionMakers.find(projectId, repository, policy) else null
        fun mayDecide(author: IssueAuthor): Boolean = requestPolicy.accepts(author) || (author.trusted && author.login.equals(decider, ignoreCase = true))
        // 답을 기다리던 사람이 번호 없이 시킨 것도 답하려던 것이다. 서버는 답하는 법만 알리고 하지 않는다(IssueRequestSubmitter).
        fun isUnnumbered(remark: Remark): Boolean = remark.isRequest && inquiries.any { it.decider != null && it.mayBeAnsweredBy(remark.author.login) && it.isOpenAt(remark.writtenAt) }
        val (answers: List<SentAnswer>, remarks: List<SentAnswer>) = all.map { SentAnswer(it, InquiryRemark.of(it, inquiries)) }.partition { it.answer != null || isUnnumbered(it.remark) }
        OutsideTalk(remarks.map { it.remark }, answers, all.filter { mayDecide(it.author) }.toSet(), inquiries.filter { it.decider != null }, question)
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
) {
    // 이 PR에서 마지막으로 받은 답.
    private val answered: Inquiry? = questions.filter { it.answer != null }.maxByOrNull { checkNotNull(it.answer).answeredAt }

    // 그 답을 GitHub에서 쓴 댓글. 화면에서 답했으면 없다.
    private val source: Remark? = answered?.let { inquiry -> answers.firstOrNull { it.isAccepted(inquiry) && it.isBy(inquiry.answer?.by) }?.remark }

    // 그 답을 한 때. 서버는 댓글을 쓰고 1분쯤 뒤에 읽는다. 그사이에 쓴 말을 놓치지 않게, GitHub에서 답했으면 그 댓글을 쓴 때다.
    private val lastAnsweredAt: Instant? = answered?.answer?.answeredAt?.let { source?.writtenAt?.coerceAtMost(it) ?: it }

    // 운영자나 최종 결정권자가 답으로 썼지만 받지 않은 것 가운데, 받은 답보다 나중이고 뜻이 다른 마지막 것. 거둔 질문에 답했거나, 마음이 바뀌었거나, 번호를 틀렸거나 적지 않았다.
    // ADE는 질문마다 처음 온 답만 받는다. 그렇다고 병합하지 말라는 말을 지나치면 안 된다. 다음 답을 받을 때까지 남는다.
    val unheard: SentAnswer? = answers.lastOrNull { it.remark in decisive && isDifferent(it) && (lastAnsweredAt == null || it.remark.writtenAt.isAfter(lastAnsweredAt) || isEdited(it)) }

    // 지금의 변경을 두고 받은 답을 한 때.
    val answeredAt: Instant? = lastAnsweredAt?.takeIf { question?.id == answered?.id }

    // 마지막으로 받은 답이 병합하지 않는다는 것이었는지. 코드가 바뀐 뒤에도 남는다.
    val isDeclined: Boolean = answered?.answer?.let { MergeDecision.of(it) } == MergeDecision.DECLINE

    // 병합한다고 정한 뒤에 나왔으면 다시 보아야 하는 말. 정할 수 없는 사람이 답으로 쓴 것도 의견이다.
    private val opinions: List<Remark> = remarks + answers.filter { it.remark !in decisive && it.decision != MergeDecision.MERGE }.map { it.remark }

    fun findOpinions(since: Instant): List<Remark> = opinions.filter { it.writtenAt.isAfter(since) }

    // 운영자나 최종 결정권자가 그 뒤에 답하거나 시켰는지.
    fun isDecidedAfter(time: Instant): Boolean = questions.any { it.answer?.answeredAt?.isAfter(time) == true } || remarks.any { it in decisive && it.isRequest && it.writtenAt.isAfter(time) }

    // 그 뒤에 isAbout인 것을 처음 물은 때. 묻지 않았으면 없다.
    fun findAskedAt(since: Instant, isAbout: (Inquiry) -> Boolean = { true }): Instant? = questions.filter { !it.askedAt.isBefore(since) && isAbout(it) }.minOfOrNull { it.askedAt }

    fun isDecisive(remark: Remark): Boolean = remark in decisive

    // since 뒤에 "/ade"로 시킨 것. 정할 수 있는 사람의 것이 먼저다.
    fun findRequest(since: Instant): Remark? {
        val requests: List<Remark> = remarks.filter { it.isRequest && it.writtenAt.isAfter(since) }
        return requests.lastOrNull { isDecisive(it) } ?: requests.lastOrNull()
    }

    // 받은 답이 없으면 그대로 병합해도 되는 "1"만 같은 뜻이다.
    private fun isDifferent(sent: SentAnswer): Boolean {
        val answer: InquiryAnswer = answered?.answer ?: return sent.decision != MergeDecision.MERGE
        val last: MergeDecision = MergeDecision.of(answer)
        return sent.decision != last || (last == MergeDecision.REVIEW && InquiryRemark.textOf(sent.remark) != answer.text)
    }

    // 답으로 받은 댓글을 나중에 고쳤다. 고쳐도 쓴 때는 그대로다. 받은 답과 같은 댓글이 없고, 그 사람이 그 질문에 먼저 쓴 다른 답만 있다.
    private fun isEdited(sent: SentAnswer): Boolean =
        source == null && answered != null && (sent.answer as? InquiryRemark.Closed)?.inquiry?.id == answered.id && answered.mayBeAnsweredBy(sent.remark.author.login) && sent.isBy(answered.answer?.by)

    private fun SentAnswer.isBy(login: String?): Boolean = remark.author.login.equals(login, ignoreCase = true)
}
