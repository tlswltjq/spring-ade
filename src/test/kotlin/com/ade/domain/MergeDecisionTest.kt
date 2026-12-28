package com.ade.domain

import java.time.Instant
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test

class MergeDecisionTest {
    @Test
    @DisplayName("1번을 고르기만 했을 때만 병합한다. 조건을 덧붙였거나 글로 답했으면 다시 리뷰한다")
    fun merges() {
        assertEquals(MergeDecision.MERGE, read(MergeDecision.MERGE_OPTION, option = 1))
        // GitHub에서 선택지의 글을 그대로 적은 것이다.
        assertEquals(MergeDecision.MERGE, read(MergeDecision.MERGE_OPTION))
        assertEquals(MergeDecision.REVIEW, read(AnswerText.join(MergeDecision.MERGE_OPTION, "환불 규칙이 그대로일 때만"), option = 1))
        assertEquals(MergeDecision.REVIEW, read("1번. 단, 환불 규칙이 그대로일 때만"))
        assertEquals(MergeDecision.REVIEW, read("병합해 주세요"))
    }

    @Test
    @DisplayName("2번을 골랐거나 2번 뒤에 까닭을 적었으면 병합하지 않는다. 2로 시작하는 다른 말은 글이다")
    fun declines() {
        assertEquals(MergeDecision.DECLINE, read(MergeDecision.DECLINE_OPTION, option = 2))
        assertEquals(MergeDecision.DECLINE, read(AnswerText.join(MergeDecision.DECLINE_OPTION, "다음 분기에 한다"), option = 2))
        listOf("2 보안 검토가 끝날 때까지", "2번. 아직 이르다", "2번\n다음 주에 한다", "2, 나중에", "병합하지 않는다").forEach { assertEquals(MergeDecision.DECLINE, read(it), it) }
        listOf("20줄만 보면 된다", "2번째 커밋은 괜찮다", "2FA를 켠 뒤에 병합한다").forEach { assertEquals(MergeDecision.REVIEW, read(it), it) }
    }

    private fun read(text: String, option: Int? = null): MergeDecision = MergeDecision.of(InquiryAnswer(text, option, by = "octo", answeredAt = Instant.EPOCH))
}
