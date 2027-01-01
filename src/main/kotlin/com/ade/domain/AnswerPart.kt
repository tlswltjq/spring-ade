package com.ade.domain

// 댓글에서 질문 하나에 답한 부분. 줄마다 "Q12 …", "Q13 …"처럼 적었으면 나눈다.
class AnswerPart private constructor(
    // 앞에 적은 질문의 번호.
    val label: Long?,
    // 번호를 뺀 글. 인용한 줄도 들어 있다. 번호만 적었으면 비어 있다.
    val text: String,
    val remark: Remark,
    // 이 댓글을 쓰기 전에 이미 끝난 질문에 답한 것이라 답에 넣지 않는다.
    val isLate: Boolean = false,
) {
    // 직접 쓴 글. "Quote reply"로 답하면 질문이 인용으로 앞에 붙는다.
    val said: String = withoutQuotes(text).ifEmpty { text }

    // 한 줄에 다른 질문의 번호도 적었는지. 어디까지가 그 질문의 답인지 알 수 없다.
    fun mentions(ids: Collection<Long>): Boolean = MENTIONED.findAll(said).any { it.groupValues[1].toLongOrNull() in ids }

    companion object {
        // former는 이미 끝난 질문이다. 인사말뿐인 댓글은 뺀다.
        fun of(remark: Remark, open: List<Inquiry>, former: List<Inquiry>): List<AnswerPart> =
            if (isSkipped(remark, open)) emptyList() else split(remark, open, former).filterNot { it.label == null && ChosenOption.isCourtesy(it.said) }

        // 줄에 단 댓글은 코드를 두고 한 말이고, "/ade"로 시작하면 질문의 답일 때만 읽는다. 나머지는 새로 시킨 일이다(IssueRequestSubmitter).
        fun isSkipped(remark: Remark, open: List<Inquiry>): Boolean {
            if (remark.line != null) return true
            if (!remark.isRequest) return false
            val text: String = InquiryRemark.bodyOf(remark)
            return !BARE_NUMBER.matches(InquiryRemark.withoutAnySignature(text)) && open.none { it.id.value == InquiryRemark.splitLabel(text)?.first }
        }

        // 이 글이 answered(이 글로 답한 질문)의 답에 모두 들어갔는지. asked는 그 이슈나 PR에서 물은 질문 모두다. 줄 앞의 번호는 split과 같게 찾는다.
        // 번호를 적은 질문 가운데 이 글로 답하지 않은 것이 있으면 그 줄은 넣지 않았다. 이미 끝났거나, 화면에서 먼저 답했거나, 받지 않아 다시 답한 질문이다.
        // 번호를 적은 줄보다 앞에 번호 없이 고른 글도 넣지 않았을 수 있다. 질문이 여럿이면 어느 질문의 것인지 알 수 없다(WrittenAnswer).
        fun isWhollyRead(remark: Remark, asked: List<Inquiry>, answered: List<Inquiry>): Boolean {
            val ids: Set<Long> = asked.map { it.id.value }.toSet()
            val late: Set<Long> = asked.filter { it.closedAt?.isBefore(remark.writtenAt) == true }.map { it.id.value }.toSet()
            val lines: List<String> = InquiryRemark.bodyOf(remark).lines().map { unwrapLabel(it, ids) }
            val starts: List<Int> = startsOf(lines, ids, late)
            if (starts.isEmpty()) return true
            if (!answered.map { it.id.value }.containsAll(starts.mapNotNull { labelOf(lines[it]) })) return false
            val before: String = lines.take(starts.first()).joinToString("\n").trim()
            return withoutQuotes(before).isEmpty() || answered.none { AnswerStatement(AnswerPart(null, before, remark), it).isDecision }
        }

        fun withoutQuotes(text: String): String = text.lines().filterNot { isQuote(it) }.joinToString("\n").trim()

        fun isQuote(line: String): Boolean = line.trimStart().startsWith(">")

        private fun split(remark: Remark, open: List<Inquiry>, former: List<Inquiry>): List<AnswerPart> {
            val text: String = InquiryRemark.bodyOf(remark)
            if (text.isEmpty()) return emptyList()
            // 이 댓글을 쓴 뒤에 끝난 질문. 답하려고 적은 번호다.
            val ended: Set<Long> = former.filter { it.closedAt?.isBefore(remark.writtenAt) != true }.map { it.id.value }.toSet()
            val late: Set<Long> = former.map { it.id.value }.toSet() - ended
            val asked: Set<Long> = open.map { it.id.value }.toSet() + ended + late
            val lines: List<String> = text.lines().map { unwrapLabel(it, asked) }
            val starts: List<Int> = startsOf(lines, asked, late)
            if (starts.isEmpty()) return listOf(readWhole(remark, text, late))
            val before: String = lines.take(starts.first()).joinToString("\n").trim()
            val quotes: String = if (withoutQuotes(before).isEmpty()) before else ""
            val parts: List<AnswerPart> = starts.mapIndexed { index, start ->
                val body: List<String> = lines.subList(start, starts.getOrElse(index + 1) { lines.size })
                // 질문의 댓글을 인용하고 그 아래에 답했으면 인용도 남긴다. 무엇에 답했는지 알 수 있다.
                if (isQuote(body.first())) return@mapIndexed labelOf(body.first()).let { AnswerPart(it, body.joinToString("\n").trim(), remark, isLate = it in late) }.takeIf { withoutQuotes(it.text).isNotEmpty() }
                val (label: Long, rest: String) = checkNotNull(InquiryRemark.splitLabel(body.joinToString("\n").trim()))
                // 인용만 하고 답했으면 그 인용이 있어야 무슨 말인지 알 수 있다.
                AnswerPart(label, if (index == 0 && quotes.isNotEmpty() && rest.isNotEmpty()) "$quotes\n\n$rest" else rest, remark, isLate = label in late)
            }.filterNotNull()
            // 끝난 질문에만 답한 댓글이면 앞의 말도 그 질문에 한 것이다.
            val isForOpen: Boolean = parts.any { it.label !in ended && !it.isLate }
            val lead: AnswerPart? = if (quotes.isEmpty() && before.isNotEmpty() && isForOpen) AnswerPart(null, before, remark) else null
            return listOfNotNull(lead) + parts.filter { it.label !in ended }
        }

        // 질문의 번호로 시작해 그 질문에 답한 줄. "Q11과 같은 방식으로 해 주세요"는 이미 끝난 질문에 답한 것이 아니라 그 질문을 말하는 글이다.
        private fun startsOf(lines: List<String>, asked: Set<Long>, late: Set<Long>): List<Int> =
            lines.indices.filter { index -> labelOf(lines[index]).let { it in asked && !(it in late && REFERRING.containsMatchIn(lines[index])) } }

        // 목록이나 굵은 글씨로 적은 번호를 "Q13 …"으로 만든다. 인용한 줄은 그대로 둔다.
        private fun unwrapLabel(line: String, asked: Set<Long>): String {
            if (isQuote(line)) return line
            val label: MatchResult = LABEL.find(line) ?: return line
            return if (label.groupValues[1].toLongOrNull() in asked) "Q${label.groupValues[1]}${line.substring(label.range.last + 1)}" else line
        }

        private fun labelOf(line: String): Long? = LABEL.find(line)?.groupValues?.get(1)?.toLongOrNull()

        // 여기에서 묻거나 물었던 질문의 번호를 적지 않았다. 모르는 번호로 시작하면 질문을 잘못 적은 것이다.
        private fun readWhole(remark: Remark, text: String, late: Set<Long>): AnswerPart =
            InquiryRemark.splitLabel(withoutQuotes(text))?.takeIf { it.first !in late }?.let { (label, rest) -> AnswerPart(label, rest, remark) } ?: AnswerPart(null, text, remark)

        private val BARE_NUMBER = Regex("(?:[Qq][0-9]+[.,:)]?\\s+)?[0-9]+번?")
        private val LABEL = Regex("""^[\s>*_\-+#`•]{0,20}[Qq]([0-9]{1,19})(?![0-9A-Za-z])[*_`]{0,3}""")
        private val REFERRING = Regex("""^[\s>*_\-+#`•]{0,20}[Qq][0-9]{1,19}[*_`]{0,3}(?:의)? ?(?:답변?|답|선택|결정|질문|내용)?(?:과|와|처럼|대로|에|에서|이랑|하고|때)(?=\s|$)""")
        private val MENTIONED = Regex("""(?<![0-9A-Za-z])[Qq]([0-9]{1,19})(?![0-9A-Za-z])""")
    }
}
