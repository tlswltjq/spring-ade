package com.ade.domain

import com.ade.ConditionalOnWorker
import com.ade.storage.AutoMergeRepository
import com.ade.storage.InquiryRepository
import java.time.Instant
import org.springframework.stereotype.Component

// 밖에서 연 PR에서 오간 말과 리뷰를 GitHub에서 읽고, 누가 정할 수 있는 사람인지 가린다.
@Component
@ConditionalOnWorker
class OutsideTalkReader(
    private val pullRequestComments: PullRequestComments,
    private val inquiryRepository: InquiryRepository,
    private val autoMergeRepository: AutoMergeRepository,
    private val requestPolicy: RequestPolicy,
    private val decisionMakers: DecisionMakers,
    private val reviewedChanges: ReviewedChanges,
) {
    // 저장소에 권한이 있는 사람과 PR을 올린 쪽의 것만 본다. 올린 쪽은 저장소에 쓸 수 있는 bot일 수도 있어 이름으로 가린다.
    // 질문은 댓글을 읽은 뒤에 읽는다(InquiryRemark).
    fun read(candidate: MergeCandidate): OutsideTalk = with(candidate) {
        val talk: PullRequestTalk = pullRequestComments.read(repository, number)
        val inquiries: List<Inquiry> = inquiryRepository.findAll(repository, number)
        val policyChangedAt: Instant? = if (policy.outside == OutsideReview.MERGE) autoMergeRepository.findPolicyChangedAt(projectId) else null
        // 판정만 하면 결정권자를 부르지 않는다. 운영자의 말만 따른다.
        val decider: String? = if (policy.outside == OutsideReview.MERGE) decisionMakers.find(projectId, repository, policy) else null
        fun mayDecide(author: IssueAuthor): Boolean = requestPolicy.accepts(author) || (author.trusted && author.login.equals(decider, ignoreCase = true))
        // 답을 기다리던 사람이 번호 없이 시킨 것도 답하려던 것이다. 서버는 답하는 법만 알리고 하지 않는다(IssueRequestSubmitter).
        fun isUnnumbered(remark: Remark): Boolean = remark.isRequest && inquiries.any { it.decider != null && it.mayBeAnsweredBy(remark.author.login) && it.isOpenAt(remark.writtenAt) }
        // 그때 답할 사람이던 결정권자. 사람을 바꿔도 그가 하지 말라고 한 것은 새 사람이 들어야 한다. 바로 뒤에 그 사람에게 물었으면 그전에 결정권자가 된 것일 수 있다.
        // 묻기 전에 결정권자를 바꿨으면 누구였는지 남지 않는다. 설정을 바꾸기 전에 권한이 있는 사람이 남긴 Request changes는, 그 사람의 마지막 결정이면 그때의 결정권자가 한 것으로 본다. 틀려도 지금의 결정권자에게 묻는 쪽이다(OutsidePullRequestReviewer.findRejection).
        fun wasDecider(remark: Remark): Boolean {
            if (remark.verdict == ReviewState.CHANGES_REQUESTED && remark in talk.verdicts && remark.author.trusted && policyChangedAt?.isAfter(remark.writtenAt) == true) return true
            val (before: List<Inquiry>, after: List<Inquiry>) = inquiries.filter { it.decider != null }.partition { !it.askedAt.isAfter(remark.writtenAt) }
            return remark.author.trusted && listOf(before.lastOrNull(), after.firstOrNull()).any { it?.decider.equals(remark.author.login, ignoreCase = true) }
        }
        // 물은 적이 있는 PR에 "/ade 2 까닭"이라고 쓴 것은 답을 기다리는 질문이 없어도 거절일 수 있다. 시킨 것으로도 읽어 리뷰어에게 넘긴다.
        fun mayRefuse(sent: SentAnswer): Boolean = sent.remark.isRequest && sent.decision == MergeDecision.DECLINE && inquiries.any { it.decider != null && !it.askedAt.isAfter(sent.remark.writtenAt) }
        // Approve나 Request changes로 리뷰한 것은 글이 없어도 답이다. 정할 수 없는 사람의 것은 글만 의견으로 본다.
        // 취소한 리뷰는 그 사람의 마지막 것이면 답을 거둔 것이다. PR을 올린 쪽도 남의 리뷰를 취소할 수 있어, 없던 것으로 치지 않고 묻는다.
        fun isVerdict(review: Remark): Boolean = (mayDecide(review.author) || wasDecider(review)) && (review.verdict != ReviewState.DISMISSED || (policy.outside == OutsideReview.MERGE && review in talk.verdicts))
        val verdicts: List<Remark> = talk.reviews.filter { isVerdict(it) }
        val all: List<SentAnswer> = ((talk.remarks - verdicts.toSet()).map { SentAnswer(it, InquiryRemark.of(it, inquiries)) } + verdicts.map { SentAnswer(it, answer = null) }).sortedBy { it.remark.writtenAt }
        val heard: List<SentAnswer> = all.filter { !it.remark.isFromServer && (it.remark.author.trusted || it.remark.author.login == now.author) }
        val (answers: List<SentAnswer>, remarks: List<SentAnswer>) = heard.partition { it.answer != null || it.remark in verdicts || isUnnumbered(it.remark) }
        val approval: SentAnswer? = heard.find { it.remark in talk.verdicts && it.remark.verdict == ReviewState.APPROVED && it.remark.author.trusted && it.remark.author.login.equals(decider, ignoreCase = true) }
        OutsideTalk(
            remarks.map { it.remark }, answers, heard.filter { (it in answers || mayRefuse(it)) && (mayDecide(it.remark.author) || wasDecider(it.remark)) },
            remarks.filter { (mayDecide(it.remark.author) || wasDecider(it.remark)) && it.decision != MergeDecision.MERGE && it.isWritten && !it.isInVerdict },
            heard.map { it.remark }.filter { mayDecide(it.author) }.toSet(), inquiries.filter { it.decider != null }, question, all,
            approval, isApprovalCurrent = approval != null && reviewedChanges.isCurrent(this, approval.remark), candidate,
        )
    }
}

// 댓글이나 리뷰 하나와, 그것을 질문의 답으로 읽은 것. 어느 질문의 답인지 적지 않았거나 리뷰면 answer가 없다.
class SentAnswer(val remark: Remark, val answer: InquiryRemark?) {
    // 리뷰는 함께 적은 글보다 Approve와 Request changes가 먼저다.
    val decision: MergeDecision = when (remark.verdict) {
        ReviewState.APPROVED -> MergeDecision.MERGE
        ReviewState.CHANGES_REQUESTED -> MergeDecision.DECLINE
        ReviewState.DISMISSED -> MergeDecision.REVIEW
        ReviewState.COMMENTED, null -> MergeDecision.of(InquiryRemark.textOf(remark))
    }

    // 질문의 번호만 있고 답이 없다. 서버가 알렸다.
    val isBlank: Boolean = remark.verdict == null && InquiryRemark.textOf(remark).isBlank()

    // Approve나 Request changes로 리뷰하며 줄에 단 댓글. 그 리뷰와 함께 정한 것이라 따로 묻지 않는다.
    val isInVerdict: Boolean = remark.line != null && (remark.review?.state == ReviewState.APPROVED || remark.review?.state == ReviewState.CHANGES_REQUESTED)

    // AI가 붙이는 서명 말고도 쓴 것이 있다.
    val isWritten: Boolean = InquiryRemark.withoutSignature(InquiryRemark.textOf(remark)).isNotBlank()

    // 묻는 글에 이 말을 함께 알렸는지 가리는 값(Inquiry.told). 알린 뒤에 고쳤으면 다시 알려야 한다.
    val key: String = "answer ${remark.key} ${remark.verdict ?: InquiryRemark.textOf(remark).hashCode()}"

    // 받은 답을 쓴 댓글이면, 지금도 그 답으로 읽히는지. 번호 없이 쓴 것은 그 뒤에 물은 질문의 답으로 읽힐 수도 있어(InquiryRemark) 뜻만 견준다.
    fun stillSays(accepted: InquiryAnswer): Boolean = (remark.isRequest || remark.verdict != null) && decision == MergeDecision.of(accepted)
}

class OutsideTalk(
    // 질문의 답으로 쓴 것을 뺀 말. 쓴 차례대로다.
    private val remarks: List<Remark>,
    // 답으로 쓴 것 모두. 거둔 질문이나 없는 번호에 쓴 것, 번호 없이 글로 쓴 것도 든다.
    private val answers: List<SentAnswer>,
    // 정할 수 있는 사람이 병합할지를 두고 쓴 것 모두. 물을 때 결정권자였던 사람의 것도 든다.
    private val statements: List<SentAnswer>,
    // 그 사람들이 답이 아니라 말로 쓴 것. "/ade"로 시킨 것도 든다.
    private val words: List<SentAnswer>,
    // 운영자나 최종 결정권자의 말. PR을 올린 쪽은 AI일 수도 있어, 자기 PR을 두고 한 말만으로 사람이 정할 것을 정하지 못한다.
    private val decisive: Set<Remark>,
    // 이 PR을 병합할지 물은 것 모두. 물은 차례다.
    private val questions: List<Inquiry>,
    // 지금의 변경을 두고 물은 것.
    question: Inquiry?,
    // PR에 있는 댓글과 정할 수 있는 사람의 리뷰 모두.
    private val posted: List<SentAnswer>,
    // 최종 결정권자의 지금 유효한 Approve. 앞의 변경에 한 것일 수도 있다.
    val approval: SentAnswer?,
    // 그 Approve가 지금의 변경을 보고 한 것인지.
    val isApprovalCurrent: Boolean,
    private val candidate: MergeCandidate,
) {
    // 이 PR에서 마지막으로 받은 답.
    private val answered: Inquiry? = questions.filter { it.answer != null }.maxByOrNull { checkNotNull(it.answer).answeredAt }

    // 그 답을 쓴 댓글. 화면에서 답했거나 댓글을 지웠으면 없다. 저장소의 이름을 바꾸면 주소가 달라져 댓글의 번호만 견준다.
    private val source: SentAnswer? = answered?.answer?.let { findSource(it) }

    // 그 답을 한 때. 서버는 댓글을 쓰고 1분쯤 뒤에 읽는다. 그사이에 쓴 말을 놓치지 않게, GitHub에서 답했으면 그 댓글을 쓴 때다.
    private val lastAnsweredAt: Instant? = answered?.answer?.let { findWrittenAt(it) }

    // 받은 답 뒤에 운영자나 최종 결정권자가 뜻이 다르게 쓴 답. 마음이 바뀐 것이다. 여럿이면 마지막 것만 본다.
    val changed: SentAnswer? = lastAnsweredAt?.let { time -> answers.lastOrNull { !it.isBlank && it.remark in decisive && it.remark.writtenAt.isAfter(time) } }?.takeIf { isDifferent(it) }

    // 정할 수 있는 사람이 병합하지 말라고 했거나 다른 말을 했지만 답으로 받지 않았고, 그 말을 들은 사람이 병합한다고 정한 적도 없는 것. 쓴 차례다.
    // ADE는 질문마다 처음 온 답만 받는다. 거둔 질문에 답했거나, 마음이 바뀌었거나, 번호를 틀렸거나 적지 않으면 받지 못한다. 그렇다고 지나치면 안 된다.
    val refusals: List<SentAnswer> = statements.filterNot { it.isBlank || it.decision == MergeDecision.MERGE || isAccepted(it) || isResolved(it) }

    // 답으로 받은 리뷰를 취소했다(Dismiss).
    val isReviewDismissed: Boolean = source?.remark?.verdict == ReviewState.DISMISSED

    // 답을 GitHub의 리뷰로 받았다.
    val isAnsweredByReview: Boolean = answered?.answer?.isReview == true

    // 번호로 답한 댓글을 나중에 고치거나 지웠거나, 답으로 받은 리뷰를 취소했다. 고쳐도 쓴 때는 그대로라 새로 쓴 것으로는 보이지 않는다. 글로 답한 것은 다듬었을 수 있어, 병합하지 않는다는 말로 바꿨을 때만 친다.
    val isAnswerEdited: Boolean = answered?.answer?.takeIf { it.url != null }?.let { if (MergeDecision.of(it) == MergeDecision.REVIEW) source?.decision == MergeDecision.DECLINE else source?.stillSays(it) != true } == true

    // 정할 수 있는 사람이 답이 아니라 말로 쓴 것 가운데, 병합한다고 정한 사람이 듣지 못한 것. "/ade" 없이 멈추라고 쓴 것일 수 있다. 정말 그런 뜻인지는 서버도 리뷰어도 확실히 가릴 수 없어 다시 묻는다.
    // 그 답 앞의 리뷰가 읽은 말은 뺀다. 그 뒤의 리뷰는 읽었어도 병합한다는 답을 따르느라 지나쳤을 수 있다. readings는 리뷰가 댓글을 읽은 때다.
    // 아직 답으로 받지 않은 Approve도 병합한다고 정한 것이다. 그 뒤에 쓴 말은 리뷰어가 읽었어도 묻는다.
    fun findUnheard(readings: List<Instant>): List<SentAnswer> {
        val readAt: Instant? = questions.filter { question -> question.answer?.let { MergeDecision.of(it) } == MergeDecision.MERGE }.minOfOrNull { question -> readings.lastOrNull { !it.isAfter(question.askedAt) } ?: Instant.MIN }
        return listOfNotNull(readAt, approval?.remark?.writtenAt).minOrNull()?.let { findOpenWords(it) }.orEmpty()
    }

    // 물을 때 함께 알릴 것. 병합한다고 답한 적이 없어도, 마지막 리뷰 뒤에 써서 리뷰어가 읽지 않은 말은 질문만 보고 답하는 사람이 모른다.
    fun findUntold(readings: List<Instant>): List<SentAnswer> = findUnheard(readings) + (findOpenWords(readings.lastOrNull() ?: Instant.MIN) - findUnheard(readings).toSet())

    private fun findOpenWords(since: Instant): List<SentAnswer> = words.filter { it.remark.writtenAt.isAfter(since) && !isResolved(it) }

    // 지금의 변경을 두고 받은 답을 한 때.
    val answeredAt: Instant? = lastAnsweredAt?.takeIf { question?.id == answered?.id }

    // 그 답까지 답한 사람이나 리뷰어가 읽은 의견의 끝. PR에서 답한 사람은 그 앞에 달린 댓글을 본 것이다. 화면에서 답한 사람은 질문만 보았으므로 마지막 리뷰(reviewedAt)까지다.
    fun findHeardUntil(reviewedAt: Instant?): Instant? {
        val time: Instant = answeredAt ?: return null
        return if (answered?.answer?.url != null) maxOf(time, reviewedAt ?: time) else reviewedAt ?: answered?.askedAt
    }

    // 마지막으로 받은 답이 글이면 그 질문과, 그 앞에 잇달아 글로 답한 질문. 받은 차례다. 그 말을 넘겨 다시 리뷰해야 한다. 코드가 바뀐 뒤에도 남는다.
    private val writtenAnswers: List<Inquiry> = questions.filter { it.answer != null }.sortedBy { checkNotNull(it.answer).answeredAt }.takeLastWhile { MergeDecision.of(checkNotNull(it.answer)) == MergeDecision.REVIEW }

    // 그 말들 가운데, 받은 뒤에 시작한 리뷰가 없는 것. review는 마지막 리뷰다.
    fun findWordsAfter(review: TaskFix?): List<Inquiry> = writtenAnswers.filter { review == null || checkNotNull(it.answer).answeredAt.isAfter(review.createdAt) }

    // 병합하지 않는다고 답했고, 그 뒤에 누구도 병합한다고 답하지 않은 것. 여럿이면 마지막 것이다. 코드가 바뀌거나 글로 답한 뒤에도 남는다.
    val declined: InquiryAnswer? = questions.mapNotNull { it.answer }.sortedBy { it.answeredAt }.takeLastWhile { MergeDecision.of(it) != MergeDecision.MERGE }.lastOrNull { MergeDecision.of(it) == MergeDecision.DECLINE }

    // 병합한다고 정한 뒤에 나왔으면 다시 보아야 하는 말. 정할 수 없는 사람이 답으로 쓴 것도 의견이다.
    private val opinions: List<Remark> = remarks + answers.filter { it.remark !in decisive && it.decision != MergeDecision.MERGE }.map { it.remark }

    fun findOpinions(since: Instant): List<Remark> = opinions.filter { it.writtenAt.isAfter(since) }

    // 운영자나 최종 결정권자가 그 뒤에 답하거나 시켰는지.
    fun isDecidedAfter(time: Instant): Boolean = questions.any { it.answer?.answeredAt?.isAfter(time) == true } || findDecisiveRequests(time).isNotEmpty()

    // 그 뒤에 누가 답했거나 시켰는지. 서버가 답을 읽은 때가 아니라 쓴 때와 견준다.
    fun isSettledAfter(time: Instant): Boolean = questions.any { question -> question.answer?.let { findWrittenAt(it) }?.isAfter(time) == true } || findDecisiveRequests(time).isNotEmpty()

    // 이미 답으로 받은 리뷰인지.
    fun isAnswer(review: Remark): Boolean = questions.any { review.isAt(it.answer?.url) }

    // 받지 않는다고 물으며 알린 Approve인지.
    fun isRefused(approval: Remark): Boolean = questions.any { OutsideAsking.unusedKeyOf(approval) in it.told }

    // 그때까지 물은 것. 거둔 것도 든다.
    fun findQuestionsUntil(time: Instant): List<Inquiry> = questions.filter { !it.askedAt.isAfter(time) }

    // 그 리뷰를 알리며 물은 것. 거둔 것도 든다.
    fun findQuestionsOn(review: TaskFix): List<Inquiry> = questions.filter { review.reviewKey in it.told }

    // 병합한다고 답했고 그 뜻이 그대로인 질문인지. 그 뒤에 병합한다는 것 말고 다르게 답했거나, 운영자나 결정권자가 "/ade"로 다시 보게 했으면 그 답으로 더 정하지 않는다. 결정권자를 바꿨어도 답할 때의 결정권자가 거둔 것은 거둔 것이다.
    fun isApproval(question: Inquiry): Boolean {
        val answer: InquiryAnswer = question.answer?.takeIf { MergeDecision.of(it) == MergeDecision.MERGE } ?: return false
        return questions.mapNotNull { it.answer }.none { it.answeredAt.isAfter(answer.answeredAt) && MergeDecision.of(it) != MergeDecision.MERGE } &&
            remarks.none { it.isRequest && it.writtenAt.isAfter(findWrittenAt(answer)) && (it in decisive || question.mayBeAnsweredBy(it.author.login)) }
    }

    // 운영자나 최종 결정권자가 그 뒤에 "/ade"로 시킨 것. "/ade 2 까닭"은 거절일 수 있어, 앞에서 넘긴 것을 정한 것으로 치지 않는다.
    fun findDecisiveRequests(since: Instant): List<Remark> = remarks.filter { remark -> remark in decisive && remark.isRequest && remark.writtenAt.isAfter(since) && statements.none { it.remark === remark } }

    fun isDecisive(remark: Remark): Boolean = remark in decisive

    // 병합한다고 답한 뒤면 듣지 못한 것을 다시 묻는 말인지(findUnheard).
    fun isAskedAgain(remark: Remark): Boolean = words.any { it.remark === remark }

    // since 뒤에 "/ade"로 시킨 것. 정할 수 있는 사람의 것이 먼저다.
    fun findRequest(since: Instant): Remark? {
        val requests: List<Remark> = remarks.filter { it.isRequest && it.writtenAt.isAfter(since) }
        return requests.lastOrNull { isDecisive(it) } ?: requests.lastOrNull()
    }

    private fun findSource(answer: InquiryAnswer): SentAnswer? = answer.url?.let { url -> posted.find { it.remark.isAt(url) } }

    private fun findWrittenAt(answer: InquiryAnswer): Instant = findSource(answer)?.remark?.writtenAt?.coerceAtMost(answer.answeredAt) ?: answer.answeredAt

    // 받은 답이거나 그것을 되풀이한 것이다. 받은 뒤에 고쳐 뜻이 달라졌거나 다른 질문에 답하는 글로 바꿨으면 받은 것이 아니다. 그 뒤에 새로 물었으면 새 질문의 답을 앞의 번호로 쓴 것일 수 있다.
    private fun isAccepted(sent: SentAnswer): Boolean {
        val repeated: Inquiry? = (sent.answer as? InquiryRemark.Closed)?.takeIf { it.isSame }?.inquiry
        return questions.any { question -> question.answer?.let { findSource(it) === sent && sent.stillSays(it) && (sent.decision != MergeDecision.REVIEW || sent.answer?.inquiry?.id == question.id) } == true } ||
            (repeated != null && questions.none { it.askedAt.isAfter(repeated.askedAt) && !it.askedAt.isAfter(sent.remark.writtenAt) })
    }

    // 쓴 사람이 그 뒤에 다시 정했거나(거절한 뒤에 글로 답한 것은 물린 것이 아니다), 누구든 그 말을 듣고 병합한다고 정했다. PR에서 답한 사람은 그 앞에 달린 댓글을 본 것이다. 화면에서 답한 사람은 질문에 적은 것만 들었다.
    // 앞의 변경에 한 Approve는 지금의 변경에 한 말을 풀지 않는다. push한 것을 모르고 열어 둔 화면에서 한 것일 수 있다.
    private fun isResolved(sent: SentAnswer): Boolean {
        fun isByAuthor(login: String?): Boolean = sent.remark.author.login.equals(login, ignoreCase = true)
        fun isLater(time: Instant): Boolean = time.isAfter(sent.remark.writtenAt)
        fun mayAnswer(remark: Remark): Boolean = remark.verdict == null || candidate.isSameChange(remark) || !isOnCurrentChange(sent.remark)
        return statements.any { it.decision == MergeDecision.MERGE && isByAuthor(it.remark.author.login) && isLater(it.remark.writtenAt) && mayAnswer(it.remark) } || questions.any { question ->
            val answer: InquiryAnswer = question.answer ?: return@any false
            // 답을 고쳐 뜻이 달라졌으면 그 답으로 풀린 것도 되돌아온다.
            if (findSource(answer)?.stillSays(answer) == false) return@any false
            // 답한 댓글을 지웠으면 언제 썼는지 알 수 없다. 물은 뒤에 쓴 거절은 듣지 못한 것으로 본다.
            val isAfter: Boolean = isLater(if (answer.url != null && findSource(answer) == null) question.askedAt else findWrittenAt(answer))
            (isAfter && isByAuthor(answer.by) && (MergeDecision.of(answer) != MergeDecision.REVIEW || sent.decision != MergeDecision.DECLINE)) || (MergeDecision.of(answer) == MergeDecision.MERGE && (sent.key in question.told || (isAfter && answer.url != null)))
        }
    }

    // 리뷰가 아니면 어느 commit을 보고 쓴 것인지 모른다. 지금의 commit을 처음 본 뒤에 썼으면 그것을 보고 쓴 것으로 친다.
    private fun isOnCurrentChange(remark: Remark): Boolean = if (remark.verdict != null) candidate.isSameChange(remark) else candidate.headSince?.isAfter(remark.writtenAt) == false

    private fun isDifferent(sent: SentAnswer): Boolean {
        val answer: InquiryAnswer = answered?.answer ?: return false
        val last: MergeDecision = MergeDecision.of(answer)
        return sent.decision != last || (last == MergeDecision.REVIEW && InquiryRemark.textOf(sent.remark) != answer.text)
    }
}
