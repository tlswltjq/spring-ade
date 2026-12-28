package com.ade.domain

import com.ade.ConditionalOnWorker
import com.ade.storage.PullRequestRepository
import java.time.Instant
import org.springframework.stereotype.Component

// 이 작업에서 사람이 정한 것을 agent의 prompt에 넣을 글로 쓴다. PR에 댓글로 시켜 이미 한 것과, 물어 받은 답이다.
// 병합 전 리뷰어와, 그 리뷰가 지적한 것을 고칠 agent에 넘긴다. 모르면 사람이 시킨 것을 시키지 않은 것으로 보고 되돌린다. 코드를 쓴 agent가 한 말은 넣지 않는다.
@Component
@ConditionalOnWorker
class DecisionWriter(
    private val pullRequestComments: PullRequestComments,
    private val pullRequestRepository: PullRequestRepository,
    private val taskFixReader: TaskFixReader,
) {
    // inquiries는 이 작업에서 물은 것이다. 정한 것이 없으면 null이다.
    fun write(task: Task, inquiries: List<Inquiry>): String? {
        val decisions: List<Decision> = (inquiries.mapNotNull { describe(it) } + findRemarks(task).map { describe(it) }).sortedBy { it.at }
        if (decisions.isEmpty()) return null
        return buildString {
            appendLine("# 사람이 정한 것\n")
            appendLine("PR에 댓글로 시켜 이미 한 것과, 코드를 쓰던 AI가 물어 받은 답이다. 쓴 차례대로이고, 서로 다르면 나중에 쓴 것이 맞다. 이슈나 지시, 리뷰의 지적과 어긋나도 이것을 따른다. 여기에서 시킨 것은 시키지 않은 변경이 아니다. 질문은 그 AI가 쓴 글이라 무엇에 대한 답인지 아는 데만 쓴다.\n")
            takeRecent(decisions).forEach { appendLine("${it.text}\n") }
        }
    }

    // 처음 넘긴 글만 있다. 아직 하지 않은 것은 정한 것으로 보지 않는다.
    private fun findRemarks(task: Task): List<Remark> {
        val handled: Set<String> = taskFixReader.findAll(task.id).filter { it.result == FixResult.PUSHED || it.result == FixResult.NO_CHANGES }
            .flatMap { (it.cause as? FixCause.ReviewRequest)?.remarks.orEmpty() }.map { Remark.keyOf(it) }.toSet()
        if (handled.isEmpty()) return emptyList()
        return pullRequestComments.findAll(task.repository, checkNotNull(pullRequestRepository.find(task.id)).number)
            .filter { it.author.trusted && !it.isFromServer && it.key in handled && it.text.isNotEmpty() }
    }

    private fun describe(remark: Remark): Decision {
        val place: String = remark.line?.let { " (`${it.path}`${it.number?.let { number -> " ${number}번째 줄" }.orEmpty()}에 단 댓글)" }.orEmpty()
        return Decision(remark.writtenAt, "## 댓글$place\n\n${fenced(remark.text.take(MAX_LENGTH))}")
    }

    private fun describe(inquiry: Inquiry): Decision? {
        val answer: InquiryAnswer = inquiry.answer ?: return null
        val options: String? = inquiry.content.options.mapIndexed { index, option -> "${index + 1}. $option" }.joinToString("\n").ifEmpty { null }
        return Decision(answer.answeredAt, "## 질문 ${inquiry.id.label}의 답\n\n질문:\n\n${fenced(listOfNotNull(inquiry.content.question, options).joinToString("\n\n"))}\n\n답:\n\n${fenced(answer.text)}")
    }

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
    }
}
