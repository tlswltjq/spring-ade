package com.ade.api.ui

import com.ade.api.AnalysisController
import com.ade.api.InvalidTaskRequestException
import com.ade.api.TaskController
import com.ade.domain.Proposal
import com.ade.domain.Question
import com.ade.domain.QuestionRecord

// 분석 화면에 적은 것. 거절됐을 때 그대로 다시 보여 준다. 보내지 않은 칸은 없다.
class AnalysisInput(
    // 질문의 번호마다 고르거나 적은 답.
    val answers: Map<Int, AnswerForm> = emptyMap(),
    // 맡기려던 제안의 번호와 그 값.
    val proposal: Pair<Int, ProposalForm>? = null,
)

class AnswerForm(
    // 선택지의 번호나 OTHER. 고르지 않았으면 빈 글이다.
    val option: String,
    // 선택지에 없는 답.
    val text: String,
) {
    val isEmpty: Boolean get() = option.isEmpty() && text.isEmpty()

    // 보낼 수 없는 답이면 그 이유. 한번 답하면 바꿀 수 없으므로, 고른 것과 적은 것이 어긋나면 어느 쪽인지 짐작하지 않는다.
    fun problem(question: Question): String? = when {
        option == OTHER && text.isEmpty() -> "Other를 고르고 답을 적지 않았습니다."
        option.isNotEmpty() && option != OTHER && text.isNotEmpty() -> "선택지를 고르고 Other에도 적었습니다. 하나만 남깁니다."
        text.length > AnalysisController.MAX_ANSWER_LENGTH -> "답은 ${AnalysisController.MAX_ANSWER_LENGTH}자까지 적습니다."
        text.isEmpty() && option.toIntOrNull() !in 1..question.options.size -> "없는 선택지입니다. 다시 고릅니다."
        else -> null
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

    // 고친 지시. 고치지 않았으면 null이다.
    fun editedInstruction(proposal: Proposal): String? {
        val written: String = fromTextarea(instruction) ?: throw InvalidTaskRequestException()
        return written.takeIf { it != fromTextarea(proposal.instruction) }.also { TaskController.validate(null, it) }
    }

    companion object {
        fun of(proposal: Proposal, agent: String) = ProposalForm(agent, proposal.scope.orEmpty(), proposal.instruction)
    }
}
