package com.ade.domain

// 질문한 뒤에 명령어 없이 쓴 댓글에서 읽은 답.
sealed interface WrittenAnswer {
    // 답으로 쓴 댓글이 없다.
    data object None : WrittenAnswer

    // by는 마지막으로 쓴 사람이고, url은 그 댓글이다.
    class Given(val choice: InquiryChoice, val by: String, val url: String) : WrittenAnswer

    // 댓글은 있지만 답으로 받을 수 없다.
    class Unusable(val reason: String) : WrittenAnswer

    // 댓글 하나에서 읽은 말. label은 앞에 적은 질문의 번호("Q12")다.
    private class Statement(val label: Long?, val text: String, val remark: Remark) {
        val number: Int? = NUMBER.matchEntire(text)?.groupValues?.get(1)?.let { it.toIntOrNull() ?: Int.MAX_VALUE }
    }

    companion object {
        // open은 함께 답을 기다리는 질문 모두이고 question도 들어 있다. remarks는 답할 수 있는 사람이 쓴 것이고 쓴 차례다.
        fun of(question: Inquiry, open: List<Inquiry>, remarks: List<Remark>): WrittenAnswer {
            val statements: List<Statement> = remarks.mapNotNull { read(it, open) }
            val named: List<Statement> = statements.filter { it.label == question.id.value }
            val others: Set<Long> = open.map { it.id.value }.toSet() - question.id.value
            // 다른 질문의 번호를 적은 것은 이 질문의 답이 아니다.
            val rest: List<Statement> = statements.filter { it.label !in others && it.label != question.id.value }
            return when {
                named.isNotEmpty() -> choose(question, named)
                rest.isEmpty() -> None
                rest.any { it.label != null } -> Unusable("댓글에 적은 번호의 질문이 여기에 없습니다. 현재 답변을 기다리는 질문은 ${labels(open)}입니다.")
                open.size > 1 -> Unusable("답변을 기다리는 질문이 여러 개(${labels(open)})라 어느 질문에 대한 답변인지 확인할 수 없습니다. `${question.id.label} 답변 내용`처럼 질문의 번호를 앞에 적은 댓글을 새로 작성해 주세요.")
                else -> choose(question, rest)
            }
        }

        fun tooLong(question: Inquiry): String = "${question.id.label}의 답변은 ${InquiryAnswer.MAX_LENGTH}자까지 작성할 수 있습니다. 줄인 내용을 댓글로 새로 작성해 주세요."

        // "/ade"로 시작하면 질문의 답일 때만 읽는다. 나머지는 새로 시킨 일이다(IssueRequestSubmitter).
        private fun read(remark: Remark, open: List<Inquiry>): Statement? {
            val (label: Long?, text: String) = InquiryRemark.statementOf(remark)
            val statement = Statement(label, text, remark)
            if (text.isEmpty() || (remark.isRequest && statement.number == null && open.none { it.id.value == label })) return null
            return statement
        }

        // 번호만 쓴 댓글이 있으면 마지막 번호를 고른 것이다. 그 사람이 따로 쓴 말은 덧붙인 조건이다.
        private fun choose(question: Inquiry, statements: List<Statement>): WrittenAnswer {
            val options: List<String> = question.content.options
            val chosen: Statement = statements.lastOrNull { it.number != null }.takeIf { options.isNotEmpty() } ?: return write(question, statements)
            val number: Int = checkNotNull(chosen.number)
            if (number !in 1..options.size) return Unusable("${question.id.label}의 선택지는 1번부터 ${options.size}번까지입니다. 번호를 확인해 댓글을 새로 작성해 주세요.")
            val added: String? = statements.filter { it.number == null && it.remark.author.login == chosen.remark.author.login }.joinToString("\n\n") { it.text }.ifEmpty { null }
            val isFitting: Boolean = AnswerText.join(options[number - 1], added).length <= InquiryAnswer.MAX_LENGTH
            return if (isFitting) Given(InquiryChoice.Option(number, added), chosen.remark.author.login, chosen.remark.url) else Unusable(tooLong(question))
        }

        // 길면 나중에 쓴 것을 남긴다. 줄여서 새로 쓰면 그것이 답이 된다.
        private fun write(question: Inquiry, statements: List<Statement>): WrittenAnswer {
            val isShared: Boolean = statements.map { it.remark.author.login }.distinct().size > 1
            val texts: List<String> = statements.map { if (isShared) "${it.remark.author.login}: ${it.text}" else it.text }
            val kept: List<String> = texts.indices.map { texts.drop(it) }.firstOrNull { it.joinToString("\n\n").length <= InquiryAnswer.MAX_LENGTH } ?: return Unusable(tooLong(question))
            val last: Remark = statements.last().remark
            return Given(InquiryChoice.Text(kept.joinToString("\n\n")), last.author.login, last.url)
        }

        private fun labels(open: List<Inquiry>): String = open.joinToString(", ") { it.id.label }

        private val NUMBER = Regex("([0-9]+)번?")
    }
}
