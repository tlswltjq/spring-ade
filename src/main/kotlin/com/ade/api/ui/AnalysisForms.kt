package com.ade.api.ui

import com.ade.api.InvalidTaskRequestException
import com.ade.api.TaskController
import com.ade.domain.Answer
import com.ade.domain.AnswerText
import com.ade.domain.DiscardEffect
import com.ade.domain.Proposal
import com.ade.domain.Question
import com.ade.domain.QuestionRecord

// 분석 화면에 적은 것. 거절됐을 때 그대로 다시 보여 준다. 보내지 않은 칸은 없다.
class AnalysisInput(
    // 질문의 번호마다 고르거나 적은 답.
    val answers: Map<Int, AnswerForm> = emptyMap(),
    // 맡기려던 제안의 번호와 그 값.
    val proposal: Pair<Int, ProposalForm>? = null,
    // 버리려 했지만 순서가 달라져 다시 확인할 제안의 번호.
    val discarding: Int? = null,
)

class AnswerForm(
    // 선택지의 번호나 OTHER. 고르지 않았으면 빈 글이다.
    val option: String,
    // 선택지를 골랐으면 덧붙인 조건, 아니면 다른 답. 적지 않았으면 빈 글이다.
    val text: String,
) {
    val isEmpty: Boolean get() = option.isEmpty() && text.isEmpty()

    // 고른 선택지의 번호. Other를 골랐거나 고르지 않았으면 null이다.
    val number: Int? = option.toIntOrNull()

    // 보낼 수 없는 답이면 그 이유. 선택지를 고르지 않고 적었으면 Other로 본다.
    fun problem(question: Question): String? = when {
        option == OTHER && text.isEmpty() -> "다른 답을 고르고 내용을 적지 않았습니다."
        option.isNotEmpty() && option != OTHER && number !in 1..question.options.size -> "없는 선택지입니다. 다시 골라 주세요."
        else -> InquiryForm.tooLong(number?.let { question.options[it - 1] }, text.ifEmpty { null }, Answer.MAX_LENGTH)
    }

    // 저장하면 남을 글. problem이 있으면 없을 수 있다.
    fun answer(question: Question): String? {
        val written: String? = text.ifEmpty { null }
        return if (number == null) written else question.options.getOrNull(number - 1)?.let { AnswerText.join(it, written) }
    }

    companion object {
        const val OTHER = "other"

        // 칸의 이름은 option-<번호>와 text-<번호>다.
        fun read(questions: List<QuestionRecord>, fields: Map<String, String>): Map<Int, AnswerForm> =
            questions.associate { it.number to AnswerForm(fields["option-${it.number}"].orEmpty(), fields["text-${it.number}"].orEmpty().trim()) }.filterValues { !it.isEmpty }
    }
}

// 제안을 맡기는 칸. 범위와 지시에는 제안의 것이 채워져 있다.
class ProposalForm(
    val agent: String = "",
    val scope: String = "",
    val instruction: String = "",
) {
    // 보낼 수 있는 값인지와 상관없이, 제안과 다른지.
    fun isEdited(proposal: Proposal): Boolean = scope.trim() != proposal.scope.orEmpty() || fromTextarea(instruction) != fromTextarea(proposal.instruction)

    // 고친 범위. 고치지 않았으면 null이다. 제안에 범위가 있으면 비울 수 없다. API에서 적지 않은 것과 구분되지 않아, 비운 것이 제안의 범위로 맡겨진다.
    fun editedScope(proposal: Proposal): String? {
        val written: String = scope.trim()
        if (written.isEmpty() && proposal.scope != null) throw InvalidTaskRequestException()
        return written.takeIf { it != proposal.scope.orEmpty() }.also { TaskController.validate(it, null) }
    }

    // 고친 지시. 고치지 않았으면 null이다. 길이는 뒤에 붙는 질문과 답까지 합쳐 ProposalDecider가 본다.
    fun editedInstruction(proposal: Proposal): String? {
        val written: String = fromTextarea(instruction) ?: throw InvalidTaskRequestException()
        return written.takeIf { it != fromTextarea(proposal.instruction) }
    }

    companion object {
        fun of(proposal: Proposal, agent: String) = ProposalForm(agent, proposal.scope.orEmpty(), proposal.instruction)
    }
}

// 제안을 버리는 칸. 버리면 순서가 어떻게 바뀐다고 보여 주었는지가 숨어 있다. 뒤의 제안이 없었으면 비어 있다.
class DiscardForm(
    val followers: List<Int> = emptyList(),
    val next: Int? = null,
) {
    fun toEffect() = DiscardEffect(followers, next)
}
