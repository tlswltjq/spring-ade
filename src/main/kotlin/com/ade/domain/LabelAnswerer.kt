package com.ade.domain

import com.ade.ConditionalOnAppMode
import com.ade.ConditionalOnWorker
import com.ade.storage.InquiryRepository
import com.ade.storage.ReplyRepository
import com.ade.storage.TaskRepository
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.temporal.ChronoUnit
import org.springframework.stereotype.Component
import org.springframework.transaction.support.TransactionTemplate

// 사람이 needs-human 라벨을 떼면, 질문한 뒤에 쓴 댓글을 답으로 받는다. 답으로 읽지 못하면 이유를 알리고 다시 묻는다.
// 댓글이 없으면 그 사람이 직접 맡겠다는 뜻으로 보고 담당자로 지정해 넘긴다(IssueHandover). 작은 수정(T1)의 질문만 추천한 선택지로 답한 것으로 본다.
// 어느 쪽으로 할지는 질문의 댓글에 알린 대로다. 답할 수 있는 사람이 무엇이든 썼으면 댓글이 없는 것으로 보지 않는다.
@Component
@ConditionalOnAppMode
@ConditionalOnWorker
class LabelAnswerer(
    private val issueComments: IssueComments,
    private val pullRequestComments: PullRequestComments,
    private val issueTracker: IssueTracker,
    private val inquiryDesk: InquiryDesk,
    private val inquiryRepository: InquiryRepository,
    private val replyRepository: ReplyRepository,
    private val taskRepository: TaskRepository,
    private val pullRequestWriter: PullRequestWriter,
    private val requestPolicy: RequestPolicy,
    private val issueHandover: IssueHandover,
    private val projectGate: ProjectGate,
    private val transactionTemplate: TransactionTemplate,
    private val clock: Clock,
) {
    // questions는 그 이슈나 PR에서 답을 기다리는 질문이다. readUntil까지 쓴 댓글은 읽었지만 답으로 받지 않은 것이다.
    fun answer(repository: RepositoryRef, number: Int, questions: List<Inquiry>, removal: LabelChange, readUntil: Instant?): LabelAnswer {
        val comments: List<WrittenComment> = readComments(repository, number)
        val asked: Map<InquiryId, Asked> = questions.associate { it.id to findAsked(it, comments) }
        // 라벨을 뗀 뒤에 물은 것은 그 사람이 보지 못했다. 같은 초에 물은 것도 마찬가지다.
        val seen: List<Inquiry> = questions.filter { asked.getValue(it.id).at.isBefore(removal.at) }
        if (seen.isEmpty()) return LabelAnswer.Unrelated
        if (removal.isBot) return LabelAnswer.Refused("`${removal.login}`이 라벨을 뗐습니다. 사람이 뗀 라벨만 답변으로 처리합니다.")
        val writers = Writers(repository)
        val (allowed: List<Inquiry>, forbidden: List<Inquiry>) = seen.partition { writers.mayAnswer(it, removal.login, removal.userId) }
        val refusals: MutableList<String> = forbidden.map { "`${removal.login}` 계정은 ${it.id.label}에 답변할 수 없습니다. ${if (isOfGoal(it)) "목표의 질문에는 ADE의 운영자만 답변할 수 있습니다." else "이 저장소의 쓰기 권한이 필요합니다."}" }.toMutableList()
        // 댓글을 읽은 뒤에 찾는다. 먼저 찾으면 그사이에 끝난 질문의 답을 이 질문의 답으로 읽을 수 있다.
        val former: List<Inquiry> = inquiryRepository.findAll(repository, number).filter { !it.isOpen }
        // 고친 댓글은 고친 때에 쓴 것으로 본다.
        val written: Map<Inquiry, List<WrittenComment>> = allowed.associateWith { question ->
            comments.filter { asked.getValue(question.id).isBefore(it) && writers.mayAnswer(question, it.remark.author.login, it.remark.author.id) }.sortedBy { it.changedAt }
        }
        val readings: Map<Inquiry, WrittenAnswer> = written.mapValues { (question, all) ->
            val (stale: List<WrittenComment>, fresh: List<WrittenComment>) = all.partition { readUntil != null && !it.changedAt.isAfter(readUntil) }
            val reading: WrittenAnswer = WrittenAnswer.of(question, allowed, fresh.ifEmpty { stale }.map { it.remark }, decider = removal.login, former)
            if (fresh.isEmpty() && reading !is WrittenAnswer.None) WrittenAnswer.Unusable("${question.id.label}에 새로 작성한 댓글이 없습니다. 라벨을 다시 붙이기 전에 쓴 댓글은 다시 읽지 않으므로 답변 전체를 댓글로 새로 작성해 주세요.") else reading
        }
        // 새로 쓴 댓글이 하나라도 있으면 답을 적으려던 것이다. 다른 질문에만 답했으면, 남은 질문이 있다고 먼저 알린다.
        val isSilent: Boolean = readings.isNotEmpty() && readings.values.all { it is WrittenAnswer.None } && written.values.flatten().none { readUntil == null || it.changedAt.isAfter(readUntil) }
        // 라벨부터 떼고 댓글을 쓰는 사람도 있다.
        if (isSilent && Instant.now(clock).isBefore(removal.at.plus(GRACE))) return LabelAnswer.Pending
        if (isSilent) refusals += settleUnanswered(repository, number, readings.keys.toList(), removal)
        else readings.forEach { (question, reading) ->
            val refusal: String? = when (reading) {
                is WrittenAnswer.Given -> submit(repository, question, reading.choice, reading.by, reading.url, note = reading.omission?.let { "${question.id.label}에 대한 답변을 확인했습니다. $it" })
                is WrittenAnswer.Unusable -> reading.reason
                WrittenAnswer.None -> "${question.id.label}에는 아직 답변이 없습니다."
            }
            refusal?.let { refusals += it }
        }
        if (refusals.isEmpty()) return LabelAnswer.Accepted
        return LabelAnswer.Refused(refusals.joinToString("\n\n"), readUntil = (written.values.flatten().map { it.changedAt } + listOfNotNull(readUntil)).maxOrNull())
    }

    // 서버가 단 것은 뺀다. 질문의 댓글은 어디에 있는지 알아야 해서 남긴다. PR이면 review를 제출하며 쓴 글과 줄에 단 댓글도 읽는다.
    private fun readComments(repository: RepositoryRef, number: Int): List<WrittenComment> {
        val posted: List<PostedComment> = issueComments.findOn(repository, number)
        val known: Set<String> = posted.map { it.remark.key }.toSet()
        val reviews: List<Remark> = if (posted.any { it.isPullRequest }) pullRequestComments.findAll(repository, number).filter { it.key !in known } else emptyList()
        return (posted.map { WrittenComment(it.remark, it.updatedAt) } + reviews.map { WrittenComment(it, it.writtenAt) })
            .sortedBy { it.remark.writtenAt }.filter { !it.isOfServer || it.questionId != null }
    }

    // 답변 없이 라벨만 뗐다. 질문의 댓글에 알린 대로 한다. 하지 못한 것은 그 이유를 돌려준다.
    private fun settleUnanswered(repository: RepositoryRef, number: Int, questions: List<Inquiry>, removal: LabelChange): List<String> {
        val promised: Map<Inquiry, UnansweredRemoval> = questions.associateWith { promiseOf(it) }
        val refusals: List<String> = promised.filterValues { it == UnansweredRemoval.ASK_AGAIN }.keys.map {
            "${if (it.subject is InquirySubject.Goal) "목표의 질문(${it.id.label})" else it.id.label}에는 답변이 필요합니다. 댓글로 답변을 작성한 뒤 라벨을 떼 주세요."
        }
        val settled: List<Inquiry> = promised.filterValues { it != UnansweredRemoval.ASK_AGAIN }.keys.toList()
        return refusals + when {
            settled.isEmpty() -> emptyList()
            // 한 이슈의 일을 사람과 ADE가 나눠 맡지 않는다. 하나라도 넘기기로 했으면 거기에서 기다리던 것을 모두 넘긴다.
            promised.values.any { it == UnansweredRemoval.HAND_OVER } ->
                // 질문을 본 뒤에 `ade` 라벨로 ADE에 맡긴 이슈면 사람에게 넘기지 않는다.
                if (issueHandover.leaveToAde(repository, number, settled, removal.login) || issueHandover.handOver(repository, number, settled, removal.login)) emptyList()
                else listOf("`${removal.login}` 계정을 담당자로 지정하지 못했습니다. 댓글로 답변을 작성한 뒤 라벨을 떼 주세요.")
            else -> settled.mapNotNull { followRecommendation(repository, it, checkNotNull(it.content.recommended), removal) }
        }
    }

    // 질문의 댓글에 무엇을 한다고 알렸는지. 물은 뒤에 추천이 생기거나 바뀌었으면, 라벨을 뗀 사람은 그 추천을 보지 못했다. 알린 것이 없으면 답변을 받는다.
    private fun promiseOf(question: Inquiry): UnansweredRemoval {
        val body: String = replyRepository.findQuestion(question)?.body ?: return UnansweredRemoval.ASK_AGAIN
        return when {
            question.subject is InquirySubject.Goal -> UnansweredRemoval.ASK_AGAIN
            question.content.recommended?.let { pullRequestWriter.tellsRecommendation(body, it) } == true -> UnansweredRemoval.FOLLOW_RECOMMENDATION
            pullRequestWriter.tellsHandover(body) -> UnansweredRemoval.HAND_OVER
            else -> UnansweredRemoval.ASK_AGAIN
        }
    }

    private fun followRecommendation(repository: RepositoryRef, question: Inquiry, recommended: Int, removal: LabelChange): String? {
        // 댓글 대신 이슈의 본문에 부족한 내용을 적었을 수 있다.
        val addition: String? = EDITED.takeIf { question.subject is InquirySubject.Triage && question.content.options[recommended - 1] != TriageCommentWriter.RETRY }
        return submit(repository, question, InquiryChoice.Option(recommended, addition), removal.login, url = null, note = "`${removal.login}`님이 댓글 없이 `${IssueLabel.NEEDS_HUMAN.text}` 라벨을 떼어, ${question.id.label}의 추천 선택지를 답변으로 처리했습니다.")
    }

    // 받지 못했으면 그 이유를 돌려준다. 그사이 화면에서 답했거나 답이 필요 없어졌으면 더 할 것이 없다.
    private fun submit(repository: RepositoryRef, question: Inquiry, choice: InquiryChoice, by: String, url: String?, note: String? = null): String? = try {
        transactionTemplate.executeWithoutResult {
            // 읽는 사이에 프로젝트가 멈추거나 막혔으면 답하지 않는다. 프로젝트를 잠근 뒤에 작업과 질문을 잠근다(IssueRequestSubmitter와 같다).
            if (!projectGate.lockReady(repository)) throw RepositoryNotAllowedException()
            inquiryDesk.answer(question.id, choice, by, url, note)
        }
        null
    } catch (_: InquiryAlreadyAnsweredException) {
        null
    } catch (_: InquiryWithdrawnException) {
        null
    } catch (_: InquiryAnswerTooLongException) {
        WrittenAnswer.tooLong(question)
    }

    // GitHub의 시각으로 견준다. 질문의 댓글을 지웠으면 서버가 단 때를 쓴다. GitHub의 시각은 초 단위다.
    private fun findAsked(question: Inquiry, comments: List<WrittenComment>): Asked {
        val reply: Reply? = replyRepository.findQuestion(question)
        val index: Int = if (reply == null) -1 else comments.indexOfFirst { it.questionId == reply.id }
        val at: Instant = if (index >= 0) comments[index].remark.writtenAt else (reply?.sentAt ?: question.askedAt).truncatedTo(ChronoUnit.SECONDS)
        // 같은 초에 쓴 것은 시각으로 앞뒤를 알 수 없어 목록의 순서로 본다.
        val earlier: Set<String> = if (index >= 0) comments.take(index + 1).map { it.remark.key }.toSet() else emptySet()
        return Asked(question.id, at, earlier)
    }

    // 목표의 일은 사람이 읽지 않고 병합할 수 있어, 저장소의 다른 구성원이 방향을 바꾸지 못하게 한다.
    private fun isOfGoal(question: Inquiry): Boolean = when (question.subject) {
        is InquirySubject.Goal -> true
        is InquirySubject.OfTask -> taskRepository.find(question.subject.taskId)?.goalId != null
        is InquirySubject.Triage -> false
    }

    // 같은 사람의 권한을 되풀이해 묻지 않는다.
    private inner class Writers(private val repository: RepositoryRef) {
        private val known: MutableMap<String, Boolean> = mutableMapOf()

        fun mayAnswer(question: Inquiry, login: String, userId: Long?): Boolean =
            if (isOfGoal(question)) requestPolicy.isOperator(userId) else known.getOrPut(login) { issueTracker.canWrite(repository, login) }
    }

    private class WrittenComment(val remark: Remark, updatedAt: Instant) {
        // 마지막으로 쓰거나 고친 때. DB에 저장한 때와 견주므로 그만큼만 둔다.
        val changedAt: Instant = maxOf(remark.writtenAt, updatedAt).truncatedTo(ChronoUnit.MICROS)

        // 맨 앞에 서버의 표시가 있으면 그 댓글의 id. 표시는 누구나 베낄 수 있다.
        val questionId: String? = Reply.idOf(remark.body)

        // email로 답하면 서버의 댓글이 표시까지 인용되어 뒤에 붙는다. 그것은 사람이 쓴 글이다.
        val isOfServer: Boolean = questionId != null || (remark.isFromServer && remark.author.isBot)
    }

    // 질문한 때. earlier는 질문의 댓글과 그보다 앞에 있는 댓글이다.
    private class Asked(private val id: InquiryId, val at: Instant, private val earlier: Set<String>) {
        // 질문보다 먼저 쓴 댓글이라도, 질문한 뒤에 고쳐 질문의 번호를 적었으면 답한 것이다.
        fun isBefore(comment: WrittenComment): Boolean = !comment.isOfServer &&
            ((!comment.remark.writtenAt.isBefore(at) && comment.remark.key !in earlier) || (!comment.changedAt.isBefore(at) && comment.remark.text.lineSequence().any { InquiryRemark.splitLabel(it)?.first == id.value }))
    }

    companion object {
        private val GRACE: Duration = Duration.ofMinutes(2)

        private const val EDITED = "질문한 뒤 이슈에 추가한 내용이 있으면 그 내용을 우선합니다."
    }
}

// 라벨을 뗀 것을 답으로 받은 결과.
sealed interface LabelAnswer {
    // 묻기 전에 뗀 것이다.
    data object Unrelated : LabelAnswer

    // 댓글을 쓰고 있을 수 있어 잠시 기다린다.
    data object Pending : LabelAnswer

    // 그 사람이 본 질문에 모두 답했다.
    data object Accepted : LabelAnswer

    // 답하지 못한 질문이 남았다. readUntil까지 쓴 댓글은 다시 읽지 않는다.
    class Refused(val reason: String, val readUntil: Instant? = null) : LabelAnswer
}
