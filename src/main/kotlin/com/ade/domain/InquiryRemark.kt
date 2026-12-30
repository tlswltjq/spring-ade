package com.ade.domain

import java.time.Duration

// 사람에게 물은 것(Inquiry)의 답으로 쓴 글. "/ade Q12 2", "/ade Q12 이렇게 한다", "/ade 2"다. 숫자 뒤에 "번"을 붙여도 같다.
// 답인지 아닌지는 글과, 그 번호(이슈나 PR)에 단 질문만으로 정한다. 질문이 닫혔는지는 보지 않는다.
// 그래서 IssueRequestSubmitter와 ReviewFixStarter 가운데 누가 먼저 읽어도 답을 새로 시킨 것으로 보지 않는다.
sealed class InquiryRemark {
    // 답하려던 질문. 어느 것인지 알 수 없으면 없다.
    open val inquiry: Inquiry? get() = null

    // 열린 질문의 답. 받을지는 InquiryDesk가 정한다.
    class Answer(override val inquiry: Inquiry, val choice: InquiryChoice) : InquiryRemark()

    // 이미 답했거나 거둔 질문의 답. isSame이면 받은 답과 같다. open은 여기에 열려 있는 다른 질문이다.
    class Closed(override val inquiry: Inquiry, val isSame: Boolean, val open: List<Inquiry>) : InquiryRemark()

    // 질문은 열려 있지만 받을 수 없는 답.
    class Unusable(override val inquiry: Inquiry, val problem: AnswerProblem) : InquiryRemark()

    // 적은 번호의 질문이 여기에 없다. 다른 곳에는 있는지 보지 않는다. open은 여기에 열려 있는 질문이다.
    class NotHere(val open: List<Inquiry>) : InquiryRemark()

    // 번호를 적지 않아 어느 질문의 답인지 알 수 없다.
    class Unclear(val open: List<Inquiry>) : InquiryRemark()

    companion object {
        // inquiries는 그 이슈나 PR에 단 질문 모두다(InquiryRepository). 댓글을 읽은 뒤에 읽는다. 먼저 읽으면 그사이에 묻고 답한 것을 새로 시킨 것으로 본다.
        // 답이 아니면 null이다.
        fun of(remark: Remark, inquiries: List<Inquiry>): InquiryRemark? {
            if (!remark.isRequest) return null
            val text: String = read(remark)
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
                    if (target != null) read(target, textAfter(named, text), open) else if (asked.isEmpty() && !MISPLACED.matches(text)) null else NotHere(open)
                }
                asked.isEmpty() || !NUMBER.matches(text) -> null
                open.isEmpty() -> read(asked.last(), text, open)
                // 하나뿐이어도, 시계의 차이로만 뒤에 쓴 것이 되는 답은 바로 앞에 닫힌 질문에 쓴 것일 수 있다.
                open.size > 1 || (asked.size > 1 && open.single().askedAt.isAfter(remark.writtenAt)) -> Unclear(open)
                else -> read(open.single(), text, open)
            }
        }

        // 답으로 쓴 글에서 앞의 "Q12"를 뺀 것.
        fun textOf(remark: Remark): String = read(remark).let { text -> NAMED.find(text)?.let { textAfter(it, text) } ?: text }

        // email로 답해 뒤에 붙은 글을 뺀 것. 명령어 없이 쓴 답을 읽을 때 쓴다(AnswerComment).
        fun bodyOf(remark: Remark): String = QuotedMail.remove(remark.text)

        // 글이 "Q12"로 시작하면 그 번호와 나머지 글. 아니면 null이다. 너무 큰 번호는 없는 질문이다.
        fun splitLabel(text: String): Pair<Long, String>? = NAMED.find(text)?.let { (it.groupValues[1].toLongOrNull() ?: Long.MAX_VALUE) to textAfter(it, text) }

        // 끝에 붙은 서명을 뗀 것. 기울임꼴로만 쓴 줄도 서명으로 보므로, 번호만 쓴 답인지 볼 때만 쓴다.
        fun withoutAnySignature(text: String): String = cutSignature(text) { ITALIC.matches(it) || GENERATED.matches(it) }

        // Claude Code가 붙인 서명을 뗀 것. 다른 글에 옮겨 적을 때 쓴다. 다른 줄은 서명처럼 보여도 하려던 말일 수 있어 둔다.
        fun withoutSignature(text: String): String = cutSignature(text) { GENERATED.matches(it) }

        // 번호만 쓴 답이면 뒤에 붙은 서명을 뗀다. 두면 고른 것이 아니라 글로 읽는다. "---" 아래에 조건을 덧붙인 것일 수도 있어, 서명처럼 보이는 것만 뗀다. 글로 쓴 답은 그대로 둔다.
        private fun read(remark: Remark): String {
            val text: String = bodyOf(remark)
            return withoutAnySignature(text).takeIf { CHOICE.matches(it) } ?: text
        }

        // 끝에 있는, "---" 아래에 서명만 있는 것을 뗀다. Claude Code의 것은 "---"가 없어도 뗀다. 댓글은 6만 자까지 쓸 수 있어 줄마다 따로 읽는다.
        private fun cutSignature(text: String, isSignature: (String) -> Boolean): String {
            val lines: List<String> = text.lines()
            var end: Int = lines.size
            while (true) {
                val rule: Int = lines.lastIndexBefore(end) { it.isNotBlank() && !isSignature(it) }
                if (rule < 0 || rule == end - 1 || !RULE.matches(lines[rule])) break
                end = rule
            }
            return lines.take(lines.lastIndexBefore(end) { it.isNotBlank() && !GENERATED.matches(it) } + 1).joinToString("\n")
        }

        private inline fun List<String>.lastIndexBefore(end: Int, predicate: (String) -> Boolean): Int = (end - 1 downTo 0).firstOrNull { predicate(this[it]) } ?: -1

        // "Q12의 답은 2번"처럼 이어 적었으면 글 전체가 답이다.
        private fun textAfter(named: MatchResult, text: String): String {
            val rest: String = text.substring(named.range.last + 1)
            return if (named.groupValues[2].isEmpty() && rest.firstOrNull()?.isWhitespace() == false) text else rest.trim()
        }

        private fun read(inquiry: Inquiry, text: String, open: List<Inquiry>): InquiryRemark {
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
                !inquiry.isOpen -> Closed(inquiry, isSame = choice != null && inquiry.answer?.text == inquiry.textOf(choice), open)
                choice != null -> Answer(inquiry, choice)
                else -> Unusable(inquiry, checkNotNull(problem))
            }
        }

        private val SKEW: Duration = Duration.ofMinutes(1)

        // 번호 바로 뒤의 "."이나 ":"은 답에 넣지 않는다.
        private val NAMED = Regex("""^[Qq]([0-9]+)(?![0-9A-Za-z_])([.,:)])?""")
        private val NUMBER = Regex("([0-9]+)번?")
        private val CHOICE = Regex("(?:[Qq][0-9]+[.,:)]?\\s+)?[0-9]+번?")

        // AI가 대신 쓴 댓글에 붙는, 기울임꼴로만 쓴 줄. 굵게 쓴 것은 하려던 말이다.
        private val RULE = Regex("""---[ \t]*""")
        private val ITALIC = Regex("""[ \t]*(?:_(?!_).+_|\*(?!\*).+\*)[ \t]*""")

        // Claude Code가 댓글이나 PR의 본문에 붙이는 줄.
        private val GENERATED = Regex("""[ \t]*[_*]?(?:🤖 )?Generated (?:by|with) \[[^\]]*]\([^)\s]*\)[_*]?[ \t]*""")
        private val MISPLACED = Regex("[Qq][0-9]+[.,:)]?\\s+[0-9]+번?")
    }
}

enum class AnswerProblem {
    // 번호만 있고 답이 없다.
    EMPTY,
    NO_SUCH_OPTION,
    TOO_LONG,
}
