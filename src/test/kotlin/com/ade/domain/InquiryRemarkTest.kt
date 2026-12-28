package com.ade.domain

import java.time.Duration
import java.time.Instant
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTimeoutPreemptively
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource

// Q12에는 선택지가 둘, Q13에는 없다.
class InquiryRemarkTest {
    private val askedAt: Instant = Instant.parse("2026-01-01T00:10:00Z")

    @ParameterizedTest
    @DisplayName("번호를 적은 글은 그 질문의 답이고, 선택지가 있을 때의 숫자는 고른 것이다. 여러 줄도 된다. 답이 아닌 글은 답으로 보지 않는다")
    // "~"는 줄바꿈이다. 답이면 질문과 고른 번호나 글이다.
    @CsvSource(
        delimiter = '|',
        value = [
            "/ade Q12 2|Q12 option 2",
            "/ade q12 02|Q12 option 2",
            "/ade Q12: 2|Q12 option 2",
            "/ade~~Q12~2|Q12 option 2",
            "/ade Q12 둘 다 아니고~- 이렇게 한다|Q12 text 둘 다 아니고~- 이렇게 한다",
            "/ade Q12 2번|Q12 option 2",
            "/ade Q12 3번|Q12 NO_SUCH_OPTION",
            "/ade Q13 2번|Q13 text 2번",
            "/ade Q14 2번|NotHere Q12,Q13",
            "/ade Q12 2번이 낫다|Q12 text 2번이 낫다",
            "/ade Q12의 답은 2번|Q12 text Q12의 답은 2번",
            "/ade Q13 2|Q13 text 2",
            "/ade Q12 3|Q12 NO_SUCH_OPTION",
            "/ade Q12 0|Q12 NO_SUCH_OPTION",
            "/ade Q12 99999999999|Q12 NO_SUCH_OPTION",
            "/ade Q12|Q12 EMPTY",
            "/ade Q12 <!-- 2 -->|Q12 EMPTY",
            "/ade Q14 2|NotHere Q12,Q13",
            "/ade Q99999999999999999999 2|NotHere Q12,Q13",
            "/ade 2|Unclear Q12,Q13",
            "/ade|-",
            "/ade 2번|Unclear Q12,Q13",
            "/ade 2번이 낫다|-",
            "/ade 2 3|-",
            "/ade #12 뒤에 2|-",
            "/ade 분석|-",
            "/ade Q12a를 고친다|-",
            "/ade Q를 고친다|-",
            "/ade 화면을 고친다. Q12 2|-",
            "Q12 2|-",
        ],
    )
    fun reads(body: String, expected: String) =
        assertEquals(expected, describe(remark(body.replace("~", "\n")), listOf(inquiry(12), inquiry(13, options = emptyList()))).replace("\n", "~"))

    @Test
    @DisplayName("번호가 없는 숫자는 열린 질문이 하나일 때만 그 답이다. 모두 닫혔으면 마지막 질문에 쓴 것으로 보고, 물은 적이 없으면 답이 아니다")
    fun readsShortForm() {
        assertEquals("-", describe(remark("/ade 2"), emptyList()))
        assertEquals("Q12 option 2", describe(remark("/ade 2"), listOf(inquiry(11, "ANSWERED"), inquiry(12))))
        assertEquals("Q13 text 2", describe(remark("/ade 2"), listOf(inquiry(13, options = emptyList()))))
        assertEquals("Q12 option 2", describe(remark("/ade 2번"), listOf(inquiry(11, "ANSWERED"), inquiry(12))))
        assertEquals("Q13 text 2번", describe(remark("/ade 2번"), listOf(inquiry(13, options = emptyList()))))
        assertEquals("-", describe(remark("/ade 2번이 낫다"), listOf(inquiry(12))))
        assertEquals("Q12 NO_SUCH_OPTION", describe(remark("/ade 3"), listOf(inquiry(12))))
        assertEquals("Q12 closed", describe(remark("/ade 2"), listOf(inquiry(11, "WITHDRAWN"), inquiry(12, "ANSWERED"))))
    }

    @Test
    @DisplayName("닫힌 질문의 답은 받은 답과 같은지만 가린다. 없는 번호나 빈 답이어도 닫힌 것이 먼저다")
    fun readsClosed() {
        val answered: List<Inquiry> = listOf(inquiry(12, "ANSWERED"))
        assertEquals(
            listOf("Q12 closed same", "Q12 closed same", "Q12 closed same", "Q12 closed", "Q12 closed", "Q12 closed"),
            listOf("Q12 1", "Q12 1번", "Q12 모두 버린다", "Q12 2", "Q12 9", "Q12").map { describe(remark("/ade $it"), answered) },
        )
        assertEquals("Q12 closed", describe(remark("/ade Q12 1"), listOf(inquiry(12, "WITHDRAWN"))))
        // 화면에서 1번에 조건을 덧붙여 답했다. 번호만 쓴 것은 다른 답이다.
        val added: List<Inquiry> = listOf(inquiry(12, "ANSWERED", addition = "관리자는 뺀다"))
        assertEquals(listOf("Q12 closed", "Q12 closed same"), listOf("Q12 1", "Q12 모두 버린다\n덧붙인 말: 관리자는 뺀다").map { describe(remark("/ade $it"), added) })
    }

    @Test
    @DisplayName("댓글로는 고른 것에 조건을 덧붙이지 않는다. 번호로 시작해도 적은 말 전체가 답이다")
    fun keepsGrammar() = assertEquals("Q12 text 2\n일주일만", describe(remark("/ade Q12 2\n일주일만"), listOf(inquiry(12))))

    @Test
    @DisplayName("묻기 전에 쓴 글은 번호가 맞을 때만 답이다. 시계의 차이는 1분까지 보고, 그것으로 닫힌 앞의 질문에 쓴 답을 뒤의 질문에 넣지 않는다")
    fun comparesTimes() {
        val asked: List<Inquiry> = listOf(inquiry(12))
        assertEquals(listOf("-", "-", "Q12 option 2"), listOf("2", "Q3 보고서를 고친다", "Q12 2").map { describe(remark("/ade $it", seconds = -61), asked) })
        assertEquals("Q12 option 2", describe(remark("/ade 2", seconds = -60), asked))

        val next: List<Inquiry> = listOf(inquiry(11, "ANSWERED", askedAt = askedAt.minusSeconds(600)), inquiry(12))
        assertEquals("Unclear Q12", describe(remark("/ade 2", seconds = -30), next))
        assertEquals("Q12 option 2", describe(remark("/ade 2", seconds = 30), next))
        assertEquals("Q11 closed", describe(remark("/ade 2", seconds = -61), next))
    }

    @Test
    @DisplayName("email로 답하면 뒤에 붙는 받은 글은 뗀다. 인용한 아래에 답을 적었으면 그대로 둔다")
    fun dropsQuotedMail() {
        val asIs: List<String> = listOf(
            "둘 다 아니다.\n\n대신 이렇게 쓴다:\n> 다시 로그인하세요.", "토큰은 버린다.\n\n보일 문구:\n\n> 다시 로그인하세요.", "문구를 바꾼다.\n> 다시 로그인하세요.", "> 모두 버린다",
            "둘 다 아니다.\n2027년 1월 1일까지만 둔다.\n안내 문구는 이렇게 작성:\n> 다시 로그인하세요.", "정한 대로 한다.\n\n2026-12-20 회의에서 작성:\n> 토큰은 30일만 둔다", "Neither.\nOn 2027-01-01 drop them.\nThis is what Kim wrote:\n> Drop them",
        )
        asIs.forEach { assertEquals("Q12 text $it", describe(remark("/ade Q12 $it"), listOf(inquiry(12)))) }

        val iPhone = "\n\n> On Dec 27, 2026, at 5:00 PM, ade[bot] <someone@example.com> wrote:\n> \n> **Q12. 답이 필요하다.**"
        listOf("/ade Q12 2", "/ade 2").forEach { assertEquals("Q12 option 2", describe(remark(it + iPhone), listOf(inquiry(12)))) }

        val korean = "\n\n2026년 12월 27일 (일) 오후 5:00, ade[bot] <someone@example.com>님이 작성:\n\n> **Q12. 답이 필요하다.**"
        assertEquals("Q12 option 2", describe(remark("/ade Q12 2$korean"), listOf(inquiry(12))))
        val quoted = "\n\nOn Sat, Dec 27, 2026 at 5:00 PM ade[bot] <\nsomeone@example.com> wrote:\n\n> **Q12. 답이 필요하다.**\n>\n> ${"배경 ".repeat(1200)}\n"
        val open: List<Inquiry> = listOf(inquiry(12))
        assertEquals("Q12 option 2", describe(remark("/ade Q12 2$quoted"), open))
        assertEquals("Q12 option 2", describe(remark("/ade 2$quoted"), open))
        assertEquals("Q12 text 일주일만 둔다\n\n그 뒤에 버린다", describe(remark("/ade Q12 일주일만 둔다\n\n그 뒤에 버린다$quoted"), open))
        assertEquals("Q12 text > 1. 모두 버린다\n이것으로", describe(remark("/ade Q12\n> 1. 모두 버린다\n이것으로"), open))
    }

    @Test
    @DisplayName("날짜와 시각이 끝없이 이어진 줄을 인용해 답해도 바로 읽는다")
    fun readsLongQuote() {
        listOf("On " + "2026-12-27 17:00 ".repeat(3500), "On " + "1111:11 ".repeat(7500)).forEach { line ->
            assertTimeoutPreemptively(Duration.ofSeconds(5), { describe(remark("/ade Q12 본다\n> $line"), listOf(inquiry(12))) }, line.take(30))
            assertTimeoutPreemptively(Duration.ofSeconds(5), { describe(remark("/ade Q12 본다\n$line\n> 글"), listOf(inquiry(12))) }, line.take(30))
        }
    }

    @Test
    @DisplayName("질문과 선택지의 번호뿐이면 물은 적이 없는 곳에 썼어도 시킨 말로 보지 않는다")
    fun refusesMisplaced() {
        assertEquals(listOf("NotHere ", "NotHere ", "NotHere ", "-", "-"), listOf("Q12 2", "q12: 2", "Q12 2번", "Q12 2번이 낫다", "Q3 보고서를 고친다").map { describe(remark("/ade $it"), emptyList()) })
    }

    @Test
    @DisplayName("너무 긴 답은 자르지 않고 받지 않는다")
    fun refusesLong() {
        assertEquals("Q12 TOO_LONG", describe(remark("/ade Q12 ${"가".repeat(2001)}"), listOf(inquiry(12))))
        assertEquals("Q12 text ${"가".repeat(2000)}", describe(remark("/ade Q12 ${"가".repeat(2000)}"), listOf(inquiry(12))))
        // 번호가 아주 길어도 끝난다.
        assertEquals("NotHere Q12", describe(remark("/ade Q${"1".repeat(60_000)} 2"), listOf(inquiry(12))))
    }

    @Test
    @DisplayName("답인지 아닌지는 질문이 닫혔는지와 상관없다")
    fun ignoresStatus() {
        listOf("/ade 2", "/ade Q12 9", "/ade Q14 1", "/ade", "/ade 고친다").forEach { body ->
            assertEquals(1, listOf("OPEN", "ANSWERED", "WITHDRAWN").map { InquiryRemark.of(remark(body), listOf(inquiry(12, it))) == null }.toSet().size, body)
        }
    }

    private fun describe(remark: Remark, inquiries: List<Inquiry>): String = when (val read: InquiryRemark? = InquiryRemark.of(remark, inquiries)) {
        null -> "-"
        is InquiryRemark.Answer -> read.inquiry.id.label + when (val choice: InquiryChoice = read.choice) {
            is InquiryChoice.Option -> " option ${choice.number}"
            is InquiryChoice.Text -> " text ${choice.text}"
        }
        is InquiryRemark.Closed -> "${read.inquiry.id.label} closed${if (read.isSame) " same" else ""}"
        is InquiryRemark.Unusable -> "${read.inquiry.id.label} ${read.problem}"
        is InquiryRemark.NotHere -> "NotHere ${read.open.joinToString(",") { it.id.label }}"
        is InquiryRemark.Unclear -> "Unclear ${read.open.joinToString(",") { it.id.label }}"
    }

    private fun remark(body: String, seconds: Long = 60) = Remark("url", IssueAuthor("octo", "OWNER"), body, askedAt.plusSeconds(seconds))

    // 답했으면 1번을 골랐다. addition은 거기에 덧붙인 말이다.
    private fun inquiry(id: Long, status: String = "OPEN", options: List<String> = listOf("모두 버린다", "기한까지 둔다"), askedAt: Instant = this.askedAt, addition: String? = null): Inquiry {
        val answer: InquiryAnswer? = if (status == "ANSWERED") InquiryAnswer(AnswerText.join(options.first(), addition), 1, "octo", askedAt) else null
        return Inquiry(InquiryId(id), InquirySubject.Goal("gol_1"), null, RepositoryRef("octo/sample"), 7, InquiryContent.of("질문", options = options), InquiryStatus.valueOf(status), answer, askedAt)
    }
}
