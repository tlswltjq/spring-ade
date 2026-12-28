package com.ade.domain

import java.time.Duration
import java.time.Instant
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTimeoutPreemptively
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.ValueSource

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
            "/ade #12, 13 뒤에|12,13|''",
            "/ade #12와 13 뒤에|12,13|''",
            "/ade #12와 #13 뒤에|12,13|''",
            "/ade #12/#13 뒤에|12,13|''",
            "/ade #12·#13 뒤에|12,13|''",
            "/ade #12 & #13 뒤에|12,13|''",
            "/ade #12 그리고 #13 뒤에|12,13|''",
            "/ade #12, 그리고 #13, 14 뒤에|12,13,14|''",
            "/ade #12, #13, 뒤에 화면만|12,13|화면만",
            "/ade #12 뒤에, #13 뒤에|12,13|''",
            "/ade #12 뒤에~#13, 14 뒤에~화면만|12,13,14|화면만",
            "/ade #12 뒤에 #13을 고친다|12|#13을 고친다",
            "/ade #12 뒤에 #13 뒤에 있는 버튼을 지운다|12|#13 뒤에 있는 버튼을 지운다",
            "/ade #12 뒤에 그리고 #13 뒤에|12,13|''",
            "/ade #12 뒤에~있는 버튼을 지운다|12|있는 버튼을 지운다",
            "/ade #12 뒤에~#13 뒤에 있는 버튼을 지운다|12|#13 뒤에 있는 버튼을 지운다",
            "/ade #12 뒤에~#13, 14 뒤에~#15 뒤에 있는 버튼을 지운다|12,13,14|#15 뒤에 있는 버튼을 지운다",
            "/ade #12 뒤에~#13 뒤에 버튼을 넣는다|12|#13 뒤에 버튼을 넣는다",
            "/ade #12 뒤에~13 뒤에 단위를 붙인다|12|13 뒤에 단위를 붙인다",
            "/ade #12 뒤에~#13 뒤에 #14가 끝난 뒤에|12|#13 뒤에 #14가 끝난 뒤에",
            "/ade #12 뒤에, #13 뒤에서 나는 오류를 고친다|12|#13 뒤에서 나는 오류를 고친다",
            "/ade #12 뒤에 30초 뒤에 닫히게 한다|12|30초 뒤에 닫히게 한다",
            "/ade #12 13 뒤에|-|#12 13 뒤에",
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

    @ParameterizedTest
    @DisplayName("순서인지 지시인지 알 수 없으면 알아챈다. 번호로 시작하고 순서를 적을 때 쓰는 말만 이어질 때다")
    @ValueSource(
        strings = [
            "#12 13 뒤에", "#99999999999 뒤에", "#12 또는 #13 뒤에", "#12~#14 뒤에", "#12번 뒤에", "#12 이슈 뒤에 고친다", "#12 PR 뒤에", "#12(로그인 고치기) 뒤에",
            "#12가 끝난 뒤에 화면만 고친다", "#12, #13이 모두 끝난 뒤에", "#12와 #13 둘 다 병합된 뒤에", "#12의 작업이 완료된 뒤에", "#12\n끝난 뒤에",
            "#12 뒤에, #13이 끝난 뒤에 고친다",
            "#12 끝나면", "#12가 끝나고 화면만 고친다", "#12, #13이 병합되면", "#12 머지되면 진행해줘", "#12 완료되면", "#12 머지 후에", "#12 완료 후", "#12 이후에", "#12 다음에", "#12가 머지한 다음에", "#12가 끝난 다음 고친다",
            "#12 병합 이후 진행", "#12 머지된 이후 진행해줘", "#12가 병합된 후에는 화면만", "#12 끝나고나서", "#12 머지되고나면",
            "#12가 머지 된 뒤에", "#12 병합이 된 뒤에", "#12가 해결된 뒤에", "#12가 처리된 뒤에", "#12가 반영된 뒤에", "#12가 완전히 끝난 뒤에", "#12 merge된 뒤에",
            "#12 뒤에~", "#12 뒤에…", "#12 뒤에요", "#12 뒤에)", "#12 뒤에(화면만)", "#12나 #13 뒤에", "#12; #13 뒤에", "#12 and #13 뒤에",
            "이슈 #12 뒤에", "PR #12 뒤에 화면만 고친다", "(#12 뒤에)", "**#12 뒤에** 고친다", "`#12` 뒤에", "- #12 뒤에", "https://github.com/octo/sample/issues/12 뒤에",
            // 뒤의 번호나 앞의 "뒤에"가 지시일 수 있다.
            "#12 뒤에 #13 뒤에 있는 버튼을 지운다", "#12 뒤에 있는 버튼을 지운다", "#12, #13 뒤에 생긴 오류를 고친다",
        ],
    )
    fun noticesUnreadOrder(text: String) = assertTrue(remark("/ade $text").hasUnreadOrder)

    // 되묻는 글이 알려 주는 대로 다시 쓴 것이다. 또 물으면 맡길 길이 없다.
    @ParameterizedTest
    @DisplayName("순서만 한 줄에 적고 지시를 다음 줄부터 적으면 지시가 무엇이든 받아들인다")
    @ValueSource(
        strings = [
            "남은 오류를 고친다", "있는 그대로 옮긴다", "생긴 오류를 고친다", "온 화면을 고친다", "나온 리뷰를 반영한다", "#12 병합 후 깨진 테스트를 고친다", "#12가 끝난 뒤에 생긴 오류를 고친다",
            "#13 뒤에 있는 버튼을 지운다", "#14가 되면 좋겠다", "\n남은 오류를 고친다",
        ],
    )
    fun acceptsInstructionOnNextLine(instruction: String) {
        listOf("#12 뒤에", "#12, #13 뒤에", "#12 뒤에,", "#12 뒤에. ").forEach { order ->
            listOf("\n", "\r\n").forEach { newline ->
                val remark: Remark = remark("/ade $order$newline$instruction")
                assertFalse(remark.hasUnreadOrder, "$order $instruction")
                assertEquals(instruction.trim(), remark.instruction)
            }
        }
        assertFalse(remark("/ade 지시: $instruction").hasUnreadOrder)
    }

    @ParameterizedTest
    @DisplayName("번호나 '뒤에'가 있어도 평범한 지시면 순서로 보지 않는다")
    @ValueSource(
        strings = [
            "#12 화면 뒤에 버튼을 넣어줘", "#12의 목록 뒤에 합계를 붙인다", "#12를 고친 뒤에 테스트를 더한다", "#12를 뒤에 둔다", "#12는 뒤에 한다", "#12 뒤에서 나는 오류를 고친다",
            "#12, #13 화면 뒤에 붙은 번호를 지운다", "#12에서 이름 뒤에 온 빈칸을 지운다", "#12처럼 3초 뒤에 닫는다", "#12", "#12를 고친다", "화면을 #12 뒤에 고친다", "#12 뒤에", "#12 뒤에 버튼 뒤에 빈칸을 둔다",
            "#12를 고친다. 알림은 저장한 뒤에 보낸다",
            "#12 다음 화면을 고친다", "#12 이후 깨진 화면을 고친다", "#12를 병합하고 나서 깨진 화면을 고친다", "#12 뒤에 온라인 결제를 고친다", "#12 뒤에 붙여넣기를 고친다",
            "#12 뒤에는 버튼이 없다", "#12 이후 화면",
            "3초 뒤에 닫는다", "12번 뒤에 줄을 바꾼다", "작업 화면 뒤에 버튼을 넣는다", "지시: #12 뒤에 있는 버튼을 지운다",
        ],
    )
    fun leavesInstruction(text: String) = assertFalse(remark("/ade $text").hasUnreadOrder)

    @Test
    @DisplayName("번호가 아주 많아도 모두 읽고, 길게 이어진 댓글에서도 오래 걸리지 않는다")
    fun readsLongOrder() {
        assertEquals((1..5_000).toSet(), remark("/ade ${(1..5_000).joinToString { "#$it" }} 뒤에").priorNumbers)
        assertTimeoutPreemptively(Duration.ofSeconds(5)) {
            listOf("\n", ", ", " #1", "와 ", "#12 뒤에 ", " 이슈", "(", "()", "12", "·", "이 끝난 ").forEach { filler ->
                val long: Remark = remark("/ade #12" + filler.repeat(60_000 / filler.length) + "고친다")
                "${long.priorNumbers} ${long.instruction.length} ${long.hasUnreadOrder}".length
            }
        }
    }

    private fun remark(body: String) = Remark("url", IssueAuthor("octo", "OWNER"), body, Instant.EPOCH)
}
