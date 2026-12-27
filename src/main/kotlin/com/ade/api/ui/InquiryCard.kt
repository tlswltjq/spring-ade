package com.ade.api.ui

import com.ade.domain.GitHubSite
import com.ade.domain.GoalId
import com.ade.domain.Inquiry
import com.ade.domain.InquiryAnswer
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
    val question: String,
    val background: String?,
    // 비어 있으면 글로만 답한다.
    val options: List<InquiryOption>,
    val otherSelected: Boolean,
    // 거절되어 다시 보여 주는, 적었던 글.
    val typed: String,
    val reason: String?,
    val asked: Moment,
    val open: Boolean,
    val answer: String?,
    // 예: octocat, 3분 전
    val answered: String?,
    // 답한 뒤 돌아갈 화면.
    val back: String,
) {
    val maxLength: Int get() = InquiryAnswer.MAX_LENGTH

    // 보내지 못한 것이 칸에 남아 있다.
    val unsent: Boolean get() = typed.isNotEmpty() || otherSelected || options.any { it.selected }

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
                question = content.question,
                background = content.background,
                options = content.options.mapIndexed { index, option ->
                    InquiryOption(index + 1, option + if (index + 1 == content.recommended) " (추천)" else "", form.option == "${index + 1}")
                },
                otherSelected = form.option == InquiryForm.OTHER,
                typed = form.text,
                reason = content.reason,
                asked = times.moment(askedAt),
                open = status == InquiryStatus.OPEN,
                answer = answer?.text,
                answered = answer?.let { given -> listOfNotNull(given.by, times.moment(given.answeredAt).text).joinToString(", ") },
                back = back,
            )
        }
    }
}

class InquiryOption(
    val number: Int,
    val label: String,
    val selected: Boolean,
)

// 답하는 칸에 적은 것. 거절됐을 때 그대로 다시 보여 준다.
class InquiryForm(
    // 선택지의 번호나 OTHER. 고르지 않았거나 선택지가 없는 질문이면 빈 글이다.
    val option: String = "",
    val text: String = "",
) {
    // 보낼 수 없는 답이면 그 이유. 한번 답하면 바꿀 수 없으므로, 고른 것과 적은 것이 어긋나면 어느 쪽인지 짐작하지 않는다.
    val problem: String? = when {
        option.isEmpty() && text.isBlank() -> "답을 고르거나 적어 주세요."
        option == OTHER && text.isBlank() -> "다른 답을 고르고 답을 적지 않았습니다."
        option.isNotEmpty() && option != OTHER && text.isNotBlank() -> "선택지를 고르고 다른 답도 적었습니다. 하나만 남겨 주세요."
        text.isNotBlank() && checkNotNull(fromTextarea(text)).length > InquiryAnswer.MAX_LENGTH -> "답은 ${InquiryAnswer.MAX_LENGTH}자까지 적습니다."
        text.isBlank() && option.toIntOrNull() == null -> "없는 선택지입니다. 다시 골라 주세요."
        else -> null
    }

    companion object {
        const val OTHER = "other"
    }
}
