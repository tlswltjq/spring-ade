package com.ade.domain

// 질문한 뒤에 명령어 없이 쓴 댓글에서 읽은 답. 뜻이 분명하지 않으면 받지 않고 다시 묻는다. 한번 받은 답은 바꿀 수 없다.
sealed interface WrittenAnswer {
    // 이 질문에 답한 댓글이 없다. 다른 질문에 답한 댓글은 있을 수 있다.
    data object None : WrittenAnswer

    // by는 정한 사람이고, url은 그 사람의 댓글이다. omission은 답에 넣지 않은 글이 무엇인지 알리는 말이다.
    class Given(val choice: InquiryChoice, val by: String, val url: String, val omission: String? = null) : WrittenAnswer

    // 댓글은 있지만 답으로 받을 수 없다.
    class Unusable(val reason: String) : WrittenAnswer

    companion object {
        // open은 함께 답을 기다리는 질문 모두이고 question도 들어 있다. former는 여기에서 이미 끝난 질문이다.
        // remarks는 답할 수 있는 사람이 쓴 것이고 쓴 차례다. decider는 라벨을 뗀 사람이다. 여러 사람이 썼으면 그 사람의 말로 정한다.
        fun of(question: Inquiry, open: List<Inquiry>, remarks: List<Remark>, decider: String, former: List<Inquiry> = emptyList()): WrittenAnswer {
            val (late: List<AnswerPart>, parts: List<AnswerPart>) = remarks.flatMap { AnswerPart.of(it, open, former) }.partition { it.isLate }
            val others: Set<Long> = open.map { it.id.value }.toSet() - question.id.value
            // 다른 질문의 번호를 적은 것은 이 질문의 답이 아니다.
            val mine: List<AnswerPart> = parts.filter { it.label !in others }
            val isSkipping: Boolean = remarks.any { AnswerPart.isSkipped(it, open) }
            val omission: String? = listOfNotNull(
                "$SKIPPED 답변에 포함하지 않았습니다.".takeIf { isSkipping },
                "이미 끝난 질문(${late.mapNotNull { it.label }.distinct().joinToString(", ") { "Q$it" }})에 적은 내용은 반영하지 않았습니다.".takeIf { late.isNotEmpty() },
            ).joinToString(" ").ifEmpty { null }
            return when {
                mine.isEmpty() && parts.isEmpty() && late.isNotEmpty() -> Unusable("댓글에 적은 질문(${late.mapNotNull { it.label }.distinct().joinToString(", ") { "Q$it" }})은 이미 끝났습니다. 현재 답변을 기다리는 질문은 ${labels(open)}입니다. $REWRITE")
                mine.isEmpty() -> if (isSkipping && parts.isEmpty()) Unusable("$SKIPPED 답변으로 처리하지 않습니다. $REWRITE") else None
                mine.any { it.label != null && it.label != question.id.value } -> Unusable("댓글에 적은 번호의 질문이 여기에 없거나 이미 끝났습니다. 현재 답변을 기다리는 질문은 ${labels(open)}입니다. $REWRITE")
                mine.any { it.mentions(others) } -> Unusable("한 줄에 질문의 번호가 여러 개 있어 ${question.id.label}의 답변이 어디까지인지 확인할 수 없습니다. 질문마다 줄을 나눠 `${question.id.label} 답변 내용`처럼 적어 주세요. $REWRITE")
                mine.any { it.label != null } -> {
                    // 질문이 여럿이면, 번호를 적지 않은 글은 모든 질문의 조건으로 덧붙인다. 고른 번호는 어느 질문의 것인지 알 수 없다.
                    val (unclear: List<AnswerPart>, clear: List<AnswerPart>) = mine.partition { it.label == null && open.size > 1 && AnswerStatement(it, question).isDecision }
                    // 아직 답하지 않은 질문이 있으면 그 질문에서 다시 묻는다.
                    if (unclear.isNotEmpty() && open.all { asked -> parts.any { it.label == asked.id.value } }) unclear(question, open) else choose(question, clear, decider, omission)
                }
                open.size > 1 -> unclear(question, open)
                else -> choose(question, mine, decider, omission)
            }
        }

        fun tooLong(question: Inquiry): String = "${question.id.label}의 답변은 고른 선택지의 글과 댓글을 모두 합해 ${InquiryAnswer.MAX_LENGTH}자까지 작성할 수 있습니다. 내용을 줄여 주세요. $REWRITE"

        private fun choose(question: Inquiry, parts: List<AnswerPart>, decider: String, omission: String?): WrittenAnswer {
            val statements: List<AnswerStatement> = parts.map { AnswerStatement(it, question) }.filterNot { it.isEmpty }
            if (statements.isEmpty()) return Unusable("${question.id.label}의 답변 내용이 비어 있습니다. $REWRITE")
            if (statements.any { it.isAmbiguous }) return Unusable("${question.id.label} 질문은 선택지의 글도 숫자라, 적은 숫자가 선택지의 번호인지 글인지 확인할 수 없습니다. `1. ${question.content.options.first()}`처럼 번호와 글을 함께 적어 주세요. $REWRITE")
            val own: List<AnswerStatement> = statements.filter { it.isBy(decider) }
            val deciding: List<AnswerStatement> = own.ifEmpty { statements }
            // 마지막에 고른 것이 답이다. 따로 쓴 말은 덧붙인 조건이다.
            val chosen: AnswerStatement = deciding.lastOrNull { it.isDecision } ?: return write(question, statements, deciding.last(), omission)
            // 고르지 않고 글만 쓴 사람은 반대하는 것일 수 있다.
            val picked: Set<Any?> = deciding.groupBy { it.by.lowercase() }.values.map { said -> said.lastOrNull { it.isDecision }?.decision }.toSet()
            if (own.isEmpty() && picked.size > 1) {
                val reason: String = if (null in picked) "여러 사람이 댓글을 작성했고, 선택지를 고르지 않은 분의 뜻을 확인할 수 없습니다" else "여러 사람이 서로 다른 선택지를 골랐습니다"
                return Unusable("${question.id.label}에 $reason. 결정할 분이 댓글을 작성한 뒤 직접 라벨을 떼 주세요.")
            }
            // 정한 사람은 그 앞에 다른 사람이 쓴 글을 보고 골랐다. 그 뒤에 쓴 것은 못 보았을 수 있어 함께 넘긴다.
            val index: Int = statements.indexOf(chosen)
            val related: List<AnswerStatement> = statements.filterIndexed { at, statement -> statement.isBy(chosen.by) || own.isEmpty() || at >= index }
            if (question.subject is InquirySubject.Goal && related.any { it.contradicts(chosen) }) return Unusable(stopUnclear(question, related))
            chosen.stopWord?.let { return Given(InquiryChoice.Text(it), chosen.by, chosen.url, omission) }
            return select(question, chosen, related, omission)
        }

        // 선택지의 번호를 골랐다.
        private fun select(question: Inquiry, chosen: AnswerStatement, related: List<AnswerStatement>, omission: String?): WrittenAnswer {
            val options: List<String> = question.content.options
            val number: Int = checkNotNull(chosen.number)
            if (number !in 1..options.size) return Unusable("${question.id.label}의 선택지는 1번부터 ${options.size}번까지입니다. 번호를 확인해 주세요. $REWRITE")
            val added: String = related.mapNotNull { if (it.isBy(chosen.by) || (it.number == number && it.words == null)) it.words else it.describe(isNamed = true) }.joinToString("\n\n")
            if (AnswerText.join(options[number - 1], added).length > InquiryAnswer.MAX_LENGTH) return Unusable(tooLong(question))
            val own: List<AnswerStatement> = related.filter { it.isBy(chosen.by) }
            val (before: List<AnswerStatement>, after: List<AnswerStatement>) = own.indexOf(chosen).let { own.take(it) to own.drop(it) }
            return when {
                after.any { statement -> statement.words?.let { ChosenOption.isDoubtful(it, number, options) } == true } -> Unusable(
                    "${question.id.label}에 ${number}번을 고른 뒤 쓴 내용이 다른 선택지를 말하거나 선택을 취소하는 것으로 보여, 무엇을 고른 것인지 확인할 수 없습니다. " +
                        "선택지의 번호만 적거나, 번호 없이 원하는 내용을 문장으로 적어 주세요. 조건에 횟수를 적을 때는 `2번` 대신 `2회`로 적어 주세요. $REWRITE",
                )
                before.any { it.number != null && it.number != number && it.words != null } ->
                    Unusable("${question.id.label}에 다른 선택지를 고르며 적은 조건이 있어, ${number}번에도 적용할지 확인할 수 없습니다. $REWRITE")
                else -> Given(InquiryChoice.Option(number, added.ifBlank { null }), chosen.by, chosen.url, omission)
            }
        }

        // 고른 번호 없이 글로만 답했다. 일부를 빼면 뜻이 달라질 수 있어, 길면 받지 않는다.
        private fun write(question: Inquiry, statements: List<AnswerStatement>, last: AnswerStatement, omission: String?): WrittenAnswer {
            val isShared: Boolean = statements.any { !it.isBy(last.by) }
            val text: String = statements.joinToString("\n\n") { it.describe(isShared) }
            return when {
                question.subject is InquirySubject.Goal && statements.any { it.mentionsStop } -> Unusable(stopUnclear(question, statements))
                AnswerStatement.needsNumber(question) ->
                    Unusable("${question.id.label} 질문은 목표를 계속할지 정하는 것이라 선택지의 번호가 필요합니다. 번호를 적고, 조건이 있으면 다음 줄에 함께 적어 주세요. $REWRITE")
                last.isDeferral -> Unusable("${question.id.label}에 나중에 답변하겠다는 댓글만 있습니다. 답변을 정한 뒤 댓글을 작성하고 라벨을 떼 주세요.")
                text.length > InquiryAnswer.MAX_LENGTH -> Unusable(tooLong(question))
                else -> Given(InquiryChoice.Text(text), last.by, last.url, omission)
            }
        }

        // 목표를 멈추면 되돌릴 수 없고, 글로 답하면 멈추라는 뜻이어도 계속하게 된다.
        private fun stopUnclear(question: Inquiry, statements: List<AnswerStatement>): String {
            val phrase: String = statements.firstNotNullOfOrNull { it.stopPhrase }?.let { "멈추라는 뜻일 수 있는 말(`${it.replace("`", "").take(MAX_PHRASE)}`)" } ?: "멈추라는 답변과 다른 내용"
            return "${question.id.label}의 답변에 ${phrase}이 있어, 목표를 멈출지 계속할지 확인할 수 없습니다. " +
                "멈추려면 ${if (AnswerStatement.needsNumber(question)) "`${GoalObstacle.STOP}`의 번호" else "`중단`"}만 적어 주세요. 계속하려면 그 말 없이 조건을 적어 주세요. ADE 화면에서도 답변할 수 있습니다. $REWRITE"
        }

        private fun unclear(question: Inquiry, open: List<Inquiry>) =
            Unusable("답변을 기다리는 질문이 여러 개(${labels(open)})라 어느 질문에 대한 답변인지 확인할 수 없습니다. `${question.id.label} 답변 내용`처럼 질문의 번호를 앞에 적어 주세요. $REWRITE")

        private fun labels(open: List<Inquiry>): String = open.joinToString(", ") { it.id.label }

        private const val MAX_PHRASE = 30

        private const val SKIPPED = "`/ade`로 시작하는 댓글과 PR의 코드 줄에 단 댓글은"

        // 받지 않은 댓글은 다시 읽지 않는다(NeedsHumanLabel.readUntil).
        private const val REWRITE = "이전 댓글은 다시 읽지 않으므로 답변 전체를 댓글로 새로 작성해 주세요."
    }
}
