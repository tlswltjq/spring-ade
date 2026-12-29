package com.ade.domain

// 댓글에서 질문 하나에 답한 부분. 줄마다 "Q12 …", "Q13 …"처럼 적었으면 나눈다.
class AnswerPart private constructor(
    // 앞에 적은 질문의 번호.
    val label: Long?,
    // 번호를 뺀 글. 인용한 줄도 들어 있다. 번호만 적었으면 비어 있다.
    val text: String,
    val remark: Remark,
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

        fun withoutQuotes(text: String): String = text.lines().filterNot { isQuote(it) }.joinToString("\n").trim()

        fun isQuote(line: String): Boolean = line.trimStart().startsWith(">")

        private fun split(remark: Remark, open: List<Inquiry>, former: List<Inquiry>): List<AnswerPart> {
            val text: String = InquiryRemark.bodyOf(remark)
            if (text.isEmpty()) return emptyList()
            // 이 댓글을 쓴 뒤에 끝난 질문. 답하려고 적은 번호다.
            val ended: Set<Long> = former.filter { it.closedAt?.isBefore(remark.writtenAt) != true }.map { it.id.value }.toSet()
            val asked: Set<Long> = open.map { it.id.value }.toSet() + ended
            val lines: List<String> = text.lines().map { unwrapLabel(it, asked) }
            val starts: List<Int> = lines.indices.filter { labelOf(lines[it]) in asked }
            if (starts.isEmpty()) return listOfNotNull(readWhole(remark, text, former))
            val before: String = lines.take(starts.first()).joinToString("\n").trim()
            val quotes: String = if (withoutQuotes(before).isEmpty()) before else ""
            val parts: List<AnswerPart> = starts.mapIndexed { index, start ->
                val body: List<String> = lines.subList(start, starts.getOrElse(index + 1) { lines.size })
                // 질문의 댓글을 인용하고 그 아래에 답했으면 인용도 남긴다. 무엇에 답했는지 알 수 있다.
                if (isQuote(body.first())) return@mapIndexed AnswerPart(labelOf(body.first()), body.joinToString("\n").trim(), remark).takeIf { withoutQuotes(it.text).isNotEmpty() }
                val (label: Long, rest: String) = checkNotNull(InquiryRemark.splitLabel(body.joinToString("\n").trim()))
                // 인용만 하고 답했으면 그 인용이 있어야 무슨 말인지 알 수 있다.
                AnswerPart(label, if (index == 0 && quotes.isNotEmpty() && rest.isNotEmpty()) "$quotes\n\n$rest" else rest, remark)
            }.filterNotNull()
            // 끝난 질문에만 답한 댓글이면 앞의 말도 그 질문에 한 것이다.
            val isForOpen: Boolean = parts.any { it.label !in ended }
            val lead: AnswerPart? = if (quotes.isEmpty() && before.isNotEmpty() && isForOpen) AnswerPart(null, before, remark) else null
            return listOfNotNull(lead) + parts.filter { it.label !in ended }
        }

        // 목록이나 굵은 글씨로 적은 번호를 "Q13 …"으로 만든다. 인용한 줄은 그대로 둔다.
        private fun unwrapLabel(line: String, asked: Set<Long>): String {
            if (isQuote(line)) return line
            val label: MatchResult = LABEL.find(line) ?: return line
            return if (label.groupValues[1].toLongOrNull() in asked) "Q${label.groupValues[1]}${line.substring(label.range.last + 1)}" else line
        }

        private fun labelOf(line: String): Long? = LABEL.find(line)?.groupValues?.get(1)?.toLongOrNull()

        // 여기에서 기다리는 질문의 번호를 적지 않았다.
        private fun readWhole(remark: Remark, text: String, former: List<Inquiry>): AnswerPart? {
            val (label: Long, rest: String) = InquiryRemark.splitLabel(withoutQuotes(text)) ?: return AnswerPart(null, text, remark)
            if (former.none { it.id.value == label }) return AnswerPart(label, rest, remark)
            // 끝난 뒤에 썼으면 "Q11과 같은 방식으로 해 주세요"처럼 그 질문을 말하는 글이다. 번호만 적었으면 질문을 잘못 적은 것이다.
            return if (BARE_NUMBER.matches(InquiryRemark.withoutAnySignature(rest))) AnswerPart(label, rest, remark) else AnswerPart(null, text, remark)
        }

        private val BARE_NUMBER = Regex("(?:[Qq][0-9]+[.,:)]?\\s+)?[0-9]+번?")
        private val LABEL = Regex("""^[\s>*_\-+#`•]{0,20}[Qq]([0-9]{1,19})(?![0-9A-Za-z])[*_`]{0,3}""")
        private val MENTIONED = Regex("""(?<![0-9A-Za-z])[Qq]([0-9]{1,19})(?![0-9A-Za-z])""")
    }
}
