package com.ade.domain

import java.time.Duration
import java.time.Instant
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTimeoutPreemptively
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
        assertTimeoutPreemptively(Duration.ofSeconds(3)) {
            listOf("/ade 목표", "/ade 목표로 시작", "/ade 목표 해", "/ade 목표 해 줘").forEach { assertEquals(false, Remark("url", IssueAuthor("octo", "OWNER"), it + " ".repeat(65_000) + "x", Instant.EPOCH).requestsGoal) }
        }
    }

    @Test
    @DisplayName("저장소의 이름이 바뀌어도 같은 댓글로 보고, 다른 댓글과는 가른다. 이미 답한 것도 알아본다")
    fun survivesRename() {
        val before = "https://github.com/octo/before/pull/12#issuecomment-1"
        val after = "https://github.com/octo/after/pull/12#issuecomment-1"

        assertEquals("pull/12#issuecomment-1", Remark.keyOf(before))
        assertEquals(Remark.keyOf(before), Remark.keyOf(after))
        val writer = PullRequestWriter()
        val reply: String = writer.taskRefused(before, "이유")
        assertEquals(listOf(true, true, false), listOf(before, after, "${after}2").map { writer.answers(reply, it) })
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

    @ParameterizedTest
    @DisplayName("첫 줄이 '/ade 목표'뿐이면 목표로 시작하게 한 것이다. 끝의 부호와 '시작해 줘'는 된다. 말이 이어지면 작업이다")
    // "~"는 줄바꿈이다.
    @CsvSource(
        delimiter = '|',
        value = [
            "/ade 목표|true|''", "/ade  목표.|true|''", "/ade 목표!\u00A0~API부터 한다|true|API부터 한다", "/ade 목표로 시작해 주세요.|true|''", "/ade 목표로 시작해 줘|true|''", "/ade 목표로 해줘~~둘째 줄~셋째 줄|true|둘째 줄~셋째 줄", "/ade 목표 시작|true|''",
            "/ade 목표를 바꾼다|false|''", "/ade 목표 화면을 고친다|false|''", "/ade 목표 #12 뒤에|false|''", "/ade~목표|false|''", "/ade|false|''",
        ],
    )
    fun readsGoal(body: String, requested: Boolean, addition: String) {
        val remark = Remark("url", IssueAuthor("octo", "OWNER"), body.replace("~", "\n"), Instant.EPOCH)
        assertEquals(requested, remark.requestsGoal)
        assertEquals(addition.replace("~", "\n"), remark.goalAddition)
    }

    @ParameterizedTest
    @DisplayName("첫 줄이 정확히 '/ade 별도 작업'일 때만 따로 맡기는 것이고, 그 말은 지시에 넣지 않는다")
    // "~"는 줄바꿈이다.
    @CsvSource(
        delimiter = '|',
        value = [
            "/ade 별도 작업|true||''",
            " /ade  별도  작업 ~화면만 고친다~API는 둔다|true||화면만 고친다~API는 둔다",
            "/ade 별도 작업~~#12 뒤에~화면만 고친다|true|12|화면만 고친다",
            "/ade 별도 작업을 만든다|false||별도 작업을 만든다",
            "/ade 별도 작업 화면을 고친다|false||별도 작업 화면을 고친다",
            "/ade~별도 작업|false||별도 작업",
            "/ade 화면을 고친다~/ade 별도 작업|false||화면을 고친다~/ade 별도 작업",
        ],
    )
    fun readsSeparate(body: String, separate: Boolean, prior: String?, instruction: String) {
        listOf("\n", "\r\n").forEach { newline ->
            val remark = Remark("url", IssueAuthor("octo", "OWNER"), body.replace("~", newline), Instant.EPOCH)
            assertEquals(separate, remark.requestsSeparately)
            assertEquals(prior.orEmpty(), remark.priorNumbers.joinToString(","))
            assertEquals(instruction.replace("~", newline), remark.instruction)
        }
    }
}
