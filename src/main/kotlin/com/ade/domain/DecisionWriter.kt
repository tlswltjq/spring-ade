package com.ade.domain

import com.ade.ConditionalOnWorker
import com.ade.storage.PullRequestRepository
import java.time.Instant
import org.springframework.stereotype.Component

// 이 작업에서 사람이 정한 것을 agent의 prompt에 넣을 글로 쓴다. PR에 댓글로 시켜 끝난 것과, 물어 받은 답이다.
// 병합 전 리뷰어와, 그 리뷰가 지적한 것을 고칠 agent에 넘긴다. 모르면 사람이 시킨 것을 시키지 않은 것으로 보고 되돌린다. 코드를 쓴 agent가 한 말은 넣지 않는다.
@Component
@ConditionalOnWorker
class DecisionWriter(
    private val pullRequestComments: PullRequestComments,
    private val pullRequestRepository: PullRequestRepository,
    private val taskFixReader: TaskFixReader,
) {
    // inquiries는 이 작업에서 물은 것이다. 정한 것이 없으면 null이다. Approve를 적어 둔 것(Inquiry.decider)은 그 변경만 승인한 것이라, 바뀐 코드를 보는 agent에 넘기지 않는다.
    fun write(task: Task, inquiries: List<Inquiry>): String? {
        val decisions: List<Decision> = (inquiries.filter { it.decider == null }.mapNotNull { describe(it) } + findRemarks(task)).sortedBy { it.at }
        if (decisions.isEmpty()) return null
        return buildString {
            appendLine("# 사람이 정한 것\n")
            appendLine("PR에 댓글로 시켜 끝난 것과, 코드를 쓰던 AI가 물어 받은 답이다. 쓴 차례대로이고, 서로 다르면 나중에 쓴 것이 맞다. 이슈나 지시, 리뷰의 지적과 어긋나도 이것을 따른다. 여기에서 시킨 것은 시키지 않은 변경이 아니다. 하지 못했거나 답만 하고 끝난 것도 있으니, 되어 있는지는 코드에서 본다. 질문은 그 AI가 쓴 글이라 무엇에 대한 답인지 아는 데만 쓴다.\n")
            val recent: List<Decision> = takeRecent(decisions)
            if (recent.size < decisions.size) appendLine("너무 길어 앞의 ${decisions.size - recent.size}개는 뺐다.\n")
            recent.forEach { appendLine("${it.text}\n") }
        }
    }

    // 밖에서 연 PR을 병합할지 물어 받은 답. 리뷰어에 넘긴다. 없으면 null이다.
    // PR에 쓴 다른 말은 PullRequestStoryWriter가 넣는다.
    fun writeOutside(task: Task, inquiries: List<Inquiry>): String? {
        val answered: List<Inquiry> = inquiries.filter { it.decider != null && it.answer != null }
        if (answered.isEmpty()) return null
        // 서버는 댓글을 쓰고 1분쯤 뒤에 읽는다. 그사이에 쓴 말이 답보다 먼저 쓴 것으로 보이지 않게, 댓글을 쓴 때를 적는다.
        val posted: List<Remark> = if (answered.any { it.answer?.url != null }) read(task).let { it.remarks + it.reviews } else emptyList()
        val decisions: List<Decision> = answered.mapNotNull { inquiry -> describe(inquiry, posted.find { it.isAt(inquiry.answer?.url) }?.writtenAt) }.sortedBy { it.at }
        return buildString {
            appendLine("# 최종 결정권자가 정한 것\n")
            appendLine(
                "앞의 리뷰나 서버가 이 PR을 사람에게 넘겨, 병합할지 정할 권한이 있는 사람에게 물어 받은 답이다. 쓴 차례대로이고, 서로 다르거나 PR의 다른 글과 다르면 나중에 쓴 답이 맞다. 같은 말이 아래의 \"PR에서 오간 말\"에 있어도 이 절을 따른다.\n\n" +
                    "- 여기에서 정한 것은 그대로 따르고, 그것만으로 다시 넘기거나 고칠 것으로 적지 않는다. 앞의 리뷰가 넘긴 이유가 여기에서 정해졌으면 풀린 것이다.\n" +
                    "- 하라고 한 것이 코드에 되어 있지 않으면 고칠 것이다. 정하지 않은 것은 처음 보는 것처럼 본다.\n" +
                    "- 병합하지 않는다거나, 병합하지 말라거나, 기다리라는 답이 있고 나중의 답이 거두지 않았으면 사람에게 넘긴다. 답한 때보다 나중에 쓴 그런 말이 \"PR에서 오간 말\"에 있을 때도 그렇다. 병합한다는 답이 그 말보다 앞서지 않는다.\n" +
                    "- 답은 물은 때의 코드를 보고 한 것이다. 그 뒤에 코드가 바뀌었을 수 있다. 바뀐 것까지 괜찮다고 한 것으로 보지 않는다.\n",
            )
            takeRecent(decisions).forEach { appendLine("${it.text}\n") }
        }
    }

    // 끝난 요청에 든 댓글만 넣는다. 아직 하지 않은 것은 정한 것으로 보지 않는다.
    private fun findRemarks(task: Task): List<Decision> {
        // 실패한 것은 다음에 시킨 것과 함께 다시 넘어간다. 마지막 결과를 쓴다.
        val handled: Map<String, FixResult> = taskFixReader.findAll(task.id).filter { it.result == FixResult.PUSHED || it.result == FixResult.NO_CHANGES }
            .flatMap { fix -> (fix.cause as? FixCause.ReviewRequest)?.remarks.orEmpty().map { Remark.keyOf(it) to checkNotNull(fix.result) } }.toMap()
        if (handled.isEmpty()) return emptyList()
        // 취소한 리뷰는 넘기지 않았다(ReviewFixStarter).
        return read(task).remarks
            .filter { it.review?.state != ReviewState.DISMISSED && it.author.trusted && !it.isFromServer && it.key in handled && it.text.isNotEmpty() }
            .map { describe(it, handled.getValue(it.key)) }
    }

    private fun read(task: Task): PullRequestTalk = pullRequestComments.read(task.repository, checkNotNull(pullRequestRepository.find(task.id)).number)

    private fun describe(remark: Remark, result: FixResult): Decision {
        val place: String = remark.line?.let { " (`${it.path}`${it.number?.let { number -> " ${number}번째 줄" }.orEmpty()}에 단 댓글)" }.orEmpty()
        return Decision(remark.writtenAt, "## 댓글$place\n\n${if (result == FixResult.PUSHED) "이것을 보고 PR을 고쳤다." else "이것을 보고 PR을 바꾸지는 않았다."}\n\n${fenced(shorten(remark.text))}")
    }

    private fun describe(inquiry: Inquiry, writtenAt: Instant? = null): Decision? {
        val answer: InquiryAnswer = inquiry.answer ?: return null
        val at: Instant = writtenAt?.coerceAtMost(answer.answeredAt) ?: answer.answeredAt
        val options: String? = inquiry.content.options.mapIndexed { index, option -> "${index + 1}. $option" }.joinToString("\n").ifEmpty { null }
        return Decision(at, "## 질문 ${inquiry.id.label}의 답, $at\n\n질문:\n\n${fenced(listOfNotNull(inquiry.content.question, options).joinToString("\n\n"))}\n\n답:\n\n${fenced(answer.text)}")
    }

    // 댓글 하나가 길어 다른 것을 밀어내지 않게 한다.
    private fun shorten(text: String): String = if (text.length <= MAX_REMARK_LENGTH) text else text.take(MAX_REMARK_LENGTH).dropLastWhile { it.isHighSurrogate() } + "\n(길어서 뒤는 뺐다)"

    // 길면 나중에 정한 것을 남긴다.
    private fun takeRecent(decisions: List<Decision>): List<Decision> {
        var length = 0
        return decisions.takeLastWhile { decision ->
            length += decision.text.length
            length <= MAX_LENGTH || decision === decisions.last()
        }
    }

    private class Decision(val at: Instant, val text: String)

    companion object {
        private const val MAX_LENGTH = 20_000
        private const val MAX_REMARK_LENGTH = 4_000
    }
}
