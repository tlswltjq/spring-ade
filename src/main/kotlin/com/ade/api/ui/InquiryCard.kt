package com.ade.api.ui

import com.ade.domain.AnswerText
import com.ade.domain.GitHubSite
import com.ade.domain.GoalId
import com.ade.domain.GoalObstacle
import com.ade.domain.Inquiry
import com.ade.domain.InquiryAnswer
import com.ade.domain.InquiryContent
import com.ade.domain.InquiryStatus
import com.ade.domain.InquirySubject

// 사람에게 물은 것 하나. ui/inquiry의 조각(card)이 작업 상세와 질문 화면에 함께 보여 준다.
class InquiryCard(
    val id: Long,
    // 예: Q12
    val label: String,
    val repo: String,
    // 질문을 단 이슈나 PR. 없으면 화면에서만 답한다.
    val issue: Int?,
    val issueHref: String?,
    // 물은 작업의 화면. 작업이 물은 것이 아니면 없다.
    val taskHref: String?,
    // 물은 Goal의 화면. Goal이 물은 것이 아니면 없다.
    val goalHref: String?,
    // 이슈를 분류한 프로젝트의 이슈 자동 처리 화면. 분류하다가 물은 것이 아니면 없다.
    val triageHref: String?,
    val question: String,
    // 에이전트가 Markdown으로 쓴 것이거나, 그 글을 옮긴 것이다. 답하기 전에 다 보게 접지 않는다.
    val background: RenderedText?,
    // 비어 있으면 글로만 답한다.
    val options: List<InquiryOption>,
    val otherSelected: Boolean,
    // 거절되어 다시 보여 주는, 적었던 글.
    val typed: String,
    val reason: String?,
    val asked: Moment,
    val open: Boolean,
    val answer: String?,
    // 먼저 온 답이 있거나 답이 필요 없어져 받지 않은 답. 적은 것이 사라지지 않게 보여 준다.
    val refused: String?,
    // 예: octocat, 3분 전
    val answered: String?,
    // 답한 뒤 돌아갈 화면.
    val back: String,
    // 멈추거나 끝내는 선택지가 있는지. 그것에 덧붙인 조건은 이어서 할 일이 없어 따르지 않는다.
    val hasEnding: Boolean,
) {
    val maxLength: Int get() = InquiryAnswer.MAX_LENGTH

    // 고른 선택지와 적은 글 사이에 붙는 말. 미리보기가 쓴다.
    val added: String get() = AnswerText.ADDED

    // 보내지 못한 것이 칸에 남아 있다.
    val unsent: Boolean get() = open && (typed.isNotEmpty() || otherSelected || options.any { it.selected })

    companion object {
        fun of(inquiry: Inquiry, back: String, site: GitHubSite, times: Times, form: InquiryForm = InquiryForm()): InquiryCard = with(inquiry) {
            InquiryCard(
                id = id.value,
                label = id.label,
                repo = repository.name,
                issue = issueNumber,
                issueHref = issueNumber?.let { site.issue(repository.name, it) },
                // 답하는 칸이 작업 상세에 있었으면 그 주소에 돌아갈 목록도 있다.
                taskHref = (subject as? InquirySubject.OfTask)?.let { "/ui/tasks/${it.taskId.value}" }?.let { if (back.substringBefore('?') == it) back else it },
                goalHref = (subject as? InquirySubject.Goal)?.let { goal -> repository.projectId?.let { GoalLink.href(it, GoalId(goal.id)) } },
                triageHref = repository.projectId?.takeIf { subject is InquirySubject.Triage }?.let { "/ui/projects/${it.value}/triage" },
                question = content.question,
                background = content.background?.let { RenderedText.of(it) },
                options = content.options.mapIndexed { index, option ->
                    InquiryOption(index + 1, option, option + if (index + 1 == content.recommended) " (추천)" else "", form.option == "${index + 1}")
                },
                otherSelected = form.option == InquiryForm.OTHER,
                typed = form.text,
                reason = content.reason?.let { if (content.recommended != null) "추천 이유: $it" else it },
                asked = times.moment(askedAt),
                open = status == InquiryStatus.OPEN,
                answer = answer?.text,
                answered = answer?.let { given -> listOfNotNull(given.by, times.moment(given.answeredAt).text).joinToString(", ") },
                refused = if (isOpen) null else form.answer(content)?.takeIf { it != answer?.text },
                back = back,
                hasEnding = subject is InquirySubject.Goal && content.options.any { it == GoalObstacle.STOP || it == GoalObstacle.FINISH },
            )
        }
    }
}

// 분석의 질문도 쓴다.
class InquiryOption(
    val number: Int,
    // 고르면 답이 되는 글.
    val text: String,
    // 추천하는 것이면 그렇다고 적은 글.
    val label: String,
    val selected: Boolean,
)

// 답하는 칸에 적은 것. 거절됐을 때 그대로 다시 보여 준다.
class InquiryForm(
    // 선택지의 번호나 OTHER. 고르지 않았거나 선택지가 없는 질문이면 빈 글이다.
    val option: String = "",
    val text: String = "",
) {
    // 고른 선택지의 번호. 다른 답을 골랐거나 고르지 않았으면 null이다.
    val number: Int? = option.toIntOrNull()

    // 덧붙인 조건이거나 다른 답. 적지 않았으면 null이다.
    val written: String? = fromTextarea(text)

    // 보낼 수 없는 답이면 그 이유. 선택지를 고르지 않고 적었으면 다른 답으로 본다.
    fun problem(content: InquiryContent): String? = when {
        option.isEmpty() && written == null -> "답을 고르거나 적어 주세요."
        option == OTHER && written == null -> "다른 답을 고르고 답을 적지 않았습니다."
        option.isNotEmpty() && option != OTHER && number == null -> "없는 선택지입니다. 다시 골라 주세요."
        else -> number?.let { content.options.getOrNull(it - 1) }.let { chosen -> tooLong(chosen, written, InquiryAnswer.MAX_LENGTH) }
    }

    // 받으면 남을 답. 적거나 고른 것이 없으면 null이다.
    fun answer(content: InquiryContent): String? = number?.let { content.options.getOrNull(it - 1) }?.let { AnswerText.join(it, written) } ?: written

    companion object {
        const val OTHER = "other"

        // 고른 것(chosen)과 적은 것(written)을 합친 답이 너무 길면 얼마나 줄일지. 분석의 질문도 쓴다.
        fun tooLong(chosen: String?, written: String?, maxLength: Int): String? {
            val excess: Int = (if (chosen == null) written.orEmpty() else AnswerText.join(chosen, written)).length - maxLength
            return if (excess <= 0) null else "답은 ${if (chosen == null) "" else "고른 선택지까지 합쳐 "}${maxLength}자까지 적습니다. ${excess}자를 줄입니다."
        }
    }
}
