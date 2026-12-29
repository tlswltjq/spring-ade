package com.ade.domain

// 사람의 답변이나 결정을 기다리는 이슈나 PR 하나. 이 동안 needs-human 라벨을 붙여 둔다(NeedsHumanKeeper).
class PersonWait(
    val number: Int,
    // 여기에 단 열린 질문. 물은 차례다.
    val questions: List<Inquiry>,
    // 자동 병합이 사람에게 넘긴 PR이면 그 commit. 아니면 없다.
    val heldCommit: String?,
) {
    // 무엇을 기다리는지. 달라지면 새로 기다리는 것이다.
    val cause: String = (questions.map { it.id.label } + listOfNotNull(heldCommit?.let { "PR $it" })).joinToString(",").take(MAX_CAUSE_LENGTH)

    // 댓글을 쓰고 라벨을 떼면 답으로 받는 질문. PR을 병합할지는 라벨로 정하지 않는다.
    val answerable: List<Inquiry> = questions.filter { it.isAnsweredByLabel }

    // 답을 기다리는 이슈의 분류.
    val triages: List<InquirySubject.Triage> = questions.map { it.subject }.filterIsInstance<InquirySubject.Triage>().distinct()

    companion object {
        private const val MAX_CAUSE_LENGTH = 500
    }
}

// ADE가 needs-human 라벨을 붙였다는 기록.
data class NeedsHumanLabel(
    val number: Int,
    // 붙일 때의 PersonWait.cause.
    val cause: String,
    // 같은 것을 기다리는 동안 라벨이 떨어져 다시 붙인 횟수.
    val reattached: Int = 0,
    // 라벨이 떨어져도 다시 붙이지 않기로 했다.
    val isDismissed: Boolean = false,
)
