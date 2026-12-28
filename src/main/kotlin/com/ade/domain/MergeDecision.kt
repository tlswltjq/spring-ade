package com.ade.domain

// 밖에서 연 PR을 병합할지 물은 것(Inquiry.decider)에 최종 결정권자가 답한 뜻.
enum class MergeDecision {
    // 물은 그 변경을 병합한다.
    MERGE,

    // 물은 그 변경은 병합하지 않는다. 덧붙인 말이 있어도 그렇다.
    DECLINE,

    // 글로 답했거나 병합에 조건을 덧붙였다. 그 말을 넘겨 다시 리뷰한다.
    REVIEW,
    ;

    companion object {
        // 물을 때의 선택지. 고르면 이 글이 답으로 저장된다.
        const val MERGE_OPTION = "지금 코드를 병합한다"
        const val DECLINE_OPTION = "병합하지 않는다"

        // GitHub에서 "2" 뒤에 까닭을 적으면 고른 것이 아니라 글이 된다(InquiryRemark). 병합하지 않는 쪽으로 읽는다.
        private val DECLINED = Regex("""^2번?(?:[\s.,:)].*)?$""", RegexOption.DOT_MATCHES_ALL)

        private val MERGED = Regex("1번?")

        fun of(answer: InquiryAnswer): MergeDecision = if (answer.option == 2) DECLINE else of(answer.text)

        // 답으로 받지 않은 글도 읽는다. 앞의 번호("Q12")는 뺀 것이다.
        fun of(text: String): MergeDecision = when {
            text == MERGE_OPTION || MERGED.matches(text) -> MERGE
            text.startsWith(DECLINE_OPTION) || DECLINED.matches(text) -> DECLINE
            else -> REVIEW
        }
    }
}
