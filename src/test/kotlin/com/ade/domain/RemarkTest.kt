package com.ade.domain

import java.time.Instant
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource

class RemarkTest {
    @Test
    @DisplayName("아주 긴 댓글도 읽는다")
    fun readsLongRemark() {
        listOf("\n", ", ", " #1").forEach { filler ->
            val remark = Remark("url", IssueAuthor("octo", "OWNER"), "/ade #12" + filler.repeat(20_000) + "고친다", Instant.EPOCH)
            assertEquals(emptySet<Int>(), remark.priorNumbers)
        }
    }

    @ParameterizedTest
    @DisplayName("시킨 말이 번호와 '뒤에'로 시작할 때만 순서로 읽고, 나머지를 지시로 둔다")
    // "~"는 줄바꿈이다.
    @CsvSource(
        delimiter = '|', nullValues = ["-"],
        value = [
            "/ade #12 뒤에|12|''",
            "/ade #12뒤에, 화면만 고친다|12|화면만 고친다",
            "/ade~~#12 뒤에~화면만 고친다|12|화면만 고친다",
            "/ade #12 뒤에!|12|''",
            "/ade #12, #13 뒤에 화면만 고친다|12,13|화면만 고친다",
            "/ade #12랑 #13 뒤에|12,13|''",
            "/ade|-|''",
            "/ade #12 뒤에서 나는 오류를 고친다|-|#12 뒤에서 나는 오류를 고친다",
            "/ade #12를 고친다|-|#12를 고친다",
            "/ade 화면을 #12 뒤에 고친다|-|화면을 #12 뒤에 고친다",
            "/ade #99999999999 뒤에|-|#99999999999 뒤에",
        ],
    )
    fun readsPrior(body: String, prior: String?, instruction: String) {
        val remark = Remark("url", IssueAuthor("octo", "OWNER"), body.replace("~", "\n"), Instant.EPOCH)
        assertEquals(prior.orEmpty(), remark.priorNumbers.joinToString(","))
        assertEquals(instruction, remark.instruction)
    }
}
