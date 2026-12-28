package com.ade.domain

import java.time.Duration

// 사람에게 물은 것(Inquiry)의 답으로 쓴 글. "/ade Q12 2", "/ade Q12 이렇게 한다", "/ade 2"다. 숫자 뒤에 "번"을 붙여도 같다.
// 답인지 아닌지는 글과, 그 번호(이슈나 PR)에 단 질문만으로 정한다. 질문이 닫혔는지는 보지 않는다.
// 그래서 IssueRequestSubmitter와 ReviewFixStarter 가운데 누가 먼저 읽어도 답을 새로 시킨 것으로 보지 않는다.
sealed class InquiryRemark {
    // 열린 질문의 답. 받을지는 InquiryDesk가 정한다.
    class Answer(val inquiry: Inquiry, val choice: InquiryChoice) : InquiryRemark()

    // 이미 답했거나 거둔 질문의 답. isSame이면 받은 답과 같다.
    class Closed(val inquiry: Inquiry, val isSame: Boolean) : InquiryRemark()

    // 질문은 열려 있지만 받을 수 없는 답.
    class Unusable(val inquiry: Inquiry, val problem: AnswerProblem) : InquiryRemark()

    // 적은 번호의 질문이 여기에 없다. 다른 곳에는 있는지 보지 않는다. open은 여기에 열려 있는 질문이다.
    class NotHere(val open: List<Inquiry>) : InquiryRemark()

    // 번호를 적지 않아 어느 질문의 답인지 알 수 없다.
    class Unclear(val open: List<Inquiry>) : InquiryRemark()

    companion object {
        // inquiries는 그 이슈나 PR에 단 질문 모두다(InquiryRepository). 댓글을 읽은 뒤에 읽는다. 먼저 읽으면 그사이에 묻고 답한 것을 새로 시킨 것으로 본다.
        // 답이 아니면 null이다.
        fun of(remark: Remark, inquiries: List<Inquiry>): InquiryRemark? {
            if (!remark.isRequest) return null
            val text: String = withoutQuotedMail(remark.text)
            // 번호 둘뿐이면 물은 적이 없는 곳에 써도 답이다. 다른 이슈의 질문에 답하려던 것이고, 시킬 말이 없다.
            if (inquiries.isEmpty()) return if (MISPLACED.matches(text)) NotHere(emptyList()) else null
            // 묻기 전에 쓴 글은 그 질문의 답이 아니다. 물은 때는 이 컴퓨터의 시계고 쓴 때는 GitHub의 시계라 조금 겹쳐 본다.
            val asked: List<Inquiry> = inquiries.filterNot { it.askedAt.isAfter(remark.writtenAt.plus(SKEW)) }
            val open: List<Inquiry> = asked.filter { it.isOpen }
            val named: MatchResult? = NAMED.find(text)
            return when {
                named != null -> {
                    // 번호는 물은 뒤에야 알 수 있어 쓴 때를 보지 않는다. 먼저 쓴 댓글을 고쳐 답할 수도 있다.
                    val target: Inquiry? = inquiries.find { it.id.value == named.groupValues[1].toLongOrNull() }
                    if (target != null) read(target, textAfter(named, text)) else if (asked.isEmpty() && !MISPLACED.matches(text)) null else NotHere(open)
                }
                asked.isEmpty() || !NUMBER.matches(text) -> null
                open.isEmpty() -> read(asked.last(), text)
                // 하나뿐이어도, 시계의 차이로만 뒤에 쓴 것이 되는 답은 바로 앞에 닫힌 질문에 쓴 것일 수 있다.
                open.size > 1 || (asked.size > 1 && open.single().askedAt.isAfter(remark.writtenAt)) -> Unclear(open)
                else -> read(open.single(), text)
            }
        }

        // "Q12의 답은 2번"처럼 이어 적었으면 글 전체가 답이다.
        private fun textAfter(named: MatchResult, text: String): String {
            val rest: String = text.substring(named.range.last + 1)
            return if (named.groupValues[2].isEmpty() && rest.firstOrNull()?.isWhitespace() == false) text else rest.trim()
        }

        // GitHub의 알림에 email로 답하면 누가 언제 썼다는 줄과 받은 글이 뒤에 붙는다. 그 줄이 있을 때만 뗀다. 사람이 인용해 적은 것은 답의 일부다.
        private fun withoutQuotedMail(text: String): String {
            val lines: List<String> = text.lines()
            val quoted: Int = lines.indexOfFirst { it.startsWith(">") }
            if (quoted <= 0 || lines.drop(quoted).any { it.isNotBlank() && !it.startsWith(">") }) return text
            val written: String = lines.take(quoted).joinToString("\n").trimEnd()
            // iPhone은 그 줄도 인용으로 적는다. 긴 줄에서는 정규식이 끝나지 않아 보지 않는다.
            if (lines[quoted].length <= MAX_HEADER && MAIL_HEADER.matches("\n" + lines[quoted].removePrefix(">").trim())) return written
            val header: MatchResult = MAIL_HEADER.find(written.takeLast(MAX_HEADER)) ?: return text
            return written.dropLast(header.value.length).trimEnd()
        }

        private fun read(inquiry: Inquiry, text: String): InquiryRemark {
            // 선택지가 없는 질문이면 숫자도 글이다.
            val number: String? = if (inquiry.content.options.isEmpty()) null else NUMBER.matchEntire(text)?.groupValues?.get(1)
            val problem: AnswerProblem? = when {
                text.isEmpty() -> AnswerProblem.EMPTY
                number != null && number.toIntOrNull() !in 1..inquiry.content.options.size -> AnswerProblem.NO_SUCH_OPTION
                text.length > InquiryAnswer.MAX_LENGTH -> AnswerProblem.TOO_LONG
                else -> null
            }
            val choice: InquiryChoice? = if (problem != null) null else if (number != null) InquiryChoice.Option(number.toInt()) else InquiryChoice.Text(text)
            return when {
                !inquiry.isOpen -> Closed(inquiry, isSame = choice != null && inquiry.answer?.text == inquiry.textOf(choice))
                choice != null -> Answer(inquiry, choice)
                else -> Unusable(inquiry, checkNotNull(problem))
            }
        }

        private val SKEW: Duration = Duration.ofMinutes(1)

        // 번호 바로 뒤의 "."이나 ":"은 답에 넣지 않는다.
        private val NAMED = Regex("""^[Qq]([0-9]+)(?![0-9A-Za-z_])([.,:)])?""")
        private val NUMBER = Regex("([0-9]+)번?")
        // "On Sat, Dec 27, 2026 at 5:00 PM ... wrote:", "2026년 12월 27일 (일) 오후 5:00, ...님이 작성:". 길면 두 줄이 된다. 사람이 쓴 날짜와 가리려고 시각까지 본다.
        private val MAIL_HEADER = Regex("""\n[ \t]*(?:On [^\n]*\d{4}|\d{4}[년.\-/])[^\n]*\d{1,2}:\d{2}[^\n]*(?:\n[^\n]*)?(?:wrote|작성):$""")
        private const val MAX_HEADER = 500
        private val MISPLACED = Regex("[Qq][0-9]+[.,:)]?\\s+[0-9]+번?")
    }
}

enum class AnswerProblem {
    // 번호만 있고 답이 없다.
    EMPTY,
    NO_SUCH_OPTION,
    TOO_LONG,
}
