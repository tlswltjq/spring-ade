package com.ade.domain

import com.ade.ConditionalOnAppMode
import com.ade.ConditionalOnWorker
import com.ade.storage.ReplyRepository
import com.ade.storage.TaskRepository
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.temporal.ChronoUnit
import org.springframework.stereotype.Component
import org.springframework.transaction.support.TransactionTemplate

// 사람이 needs-human 라벨을 떼면, 질문한 뒤에 쓴 댓글을 답으로 받는다. 댓글이 없으면 추천한 선택지로 답한 것으로 본다.
@Component
@ConditionalOnAppMode
@ConditionalOnWorker
class LabelAnswerer(
    private val issueComments: IssueComments,
    private val issueTracker: IssueTracker,
    private val inquiryDesk: InquiryDesk,
    private val replyRepository: ReplyRepository,
    private val taskRepository: TaskRepository,
    private val requestPolicy: RequestPolicy,
    private val projectGate: ProjectGate,
    private val transactionTemplate: TransactionTemplate,
    private val clock: Clock,
) {
    // questions는 그 이슈나 PR에서 답을 기다리는 질문이다.
    fun answer(repository: RepositoryRef, number: Int, questions: List<Inquiry>, removal: LabelChange): LabelAnswer {
        val comments: List<PostedComment> = issueComments.findOn(repository, number)
        val askedAt: Map<InquiryId, Instant> = questions.associate { it.id to findAskedAt(it, comments) }
        // 라벨을 뗀 뒤에 물은 것은 그 사람이 보지 못했다.
        val seen: List<Inquiry> = questions.filter { !askedAt.getValue(it.id).isAfter(removal.at) }
        if (seen.isEmpty()) return LabelAnswer.Unrelated
        if (removal.isBot) return LabelAnswer.Refused("`${removal.login}`이 라벨을 뗐습니다. 사람이 뗀 라벨만 답변으로 처리합니다.")
        val writers = Writers(repository)
        val (allowed: List<Inquiry>, forbidden: List<Inquiry>) = seen.partition { writers.mayAnswer(it, removal.login, removal.userId) }
        val refusals: MutableList<String> = forbidden.map { "`${removal.login}` 계정은 ${it.id.label}에 답변할 수 없습니다. ${if (isOfGoal(it)) "목표의 질문에는 ADE의 운영자만 답변할 수 있습니다." else "이 저장소의 쓰기 권한이 필요합니다."}" }.toMutableList()
        val readings: Map<Inquiry, WrittenAnswer> = allowed.associateWith { question ->
            WrittenAnswer.of(question, allowed, comments.map { it.remark }.filter { !it.isFromServer && !it.writtenAt.isBefore(askedAt.getValue(question.id)) && it.author.trusted && writers.mayAnswer(question, it.author.login, it.author.id) })
        }
        val isSilent: Boolean = readings.isNotEmpty() && readings.values.all { it is WrittenAnswer.None }
        // 라벨부터 떼고 댓글을 쓰는 사람도 있다.
        if (isSilent && Instant.now(clock).isBefore(removal.at.plus(GRACE))) return LabelAnswer.Pending
        readings.forEach { (question, reading) ->
            val refusal: String? = when (reading) {
                is WrittenAnswer.Given -> submit(repository, question, reading.choice, reading.by, reading.url)
                is WrittenAnswer.Unusable -> reading.reason
                WrittenAnswer.None -> if (isSilent) followRecommendation(repository, question, removal) else "${question.id.label}에는 아직 답변이 없습니다."
            }
            refusal?.let { refusals += it }
        }
        return if (refusals.isEmpty()) LabelAnswer.Accepted else LabelAnswer.Refused(refusals.joinToString("\n\n"))
    }

    private fun followRecommendation(repository: RepositoryRef, question: Inquiry, removal: LabelChange): String? {
        val recommended: Int = question.content.recommended ?: return "${question.id.label}에는 추천 선택지가 없어 답변이 필요합니다. 댓글로 답변을 작성한 뒤 라벨을 떼 주세요."
        return submit(repository, question, InquiryChoice.Option(recommended), removal.login, url = null, note = "`${removal.login}`님이 댓글 없이 `${IssueLabel.NEEDS_HUMAN.text}` 라벨을 떼어, ${question.id.label}의 추천 선택지를 답변으로 처리했습니다.")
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
    private fun findAskedAt(question: Inquiry, comments: List<PostedComment>): Instant {
        val reply: Reply? = replyRepository.findQuestion(question)
        val posted: Instant? = reply?.let { comments.find { comment -> Reply.idOf(comment.remark.body) == it.id }?.remark?.writtenAt }
        return posted ?: (reply?.sentAt ?: question.askedAt).truncatedTo(ChronoUnit.SECONDS)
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

    companion object {
        private val GRACE: Duration = Duration.ofMinutes(2)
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

    // 답하지 못한 질문이 남았다.
    class Refused(val reason: String) : LabelAnswer
}
