package com.ade.domain

// 질문한 뒤에 명령어 없이 쓴 댓글에서 읽은 답. 뜻이 분명하지 않으면 받지 않고 다시 묻는다. 한번 받은 답은 바꿀 수 없다.
sealed interface WrittenAnswer {
    // 답으로 쓴 댓글이 없다.
    data object None : WrittenAnswer

    // by는 정한 사람이고, url은 그 사람의 댓글이다.
    class Given(val choice: InquiryChoice, val by: String, val url: String) : WrittenAnswer

    // 댓글은 있지만 답으로 받을 수 없다.
    class Unusable(val reason: String) : WrittenAnswer

    // 질문 하나에 답한 말.
    private class Statement(part: AnswerPart, question: Inquiry) {
        val by: String = part.remark.author.login
        val url: String = part.remark.url
        private val options: List<String> = question.content.options

        // 멈추라는 말뿐이면 그 말.
        val stopWord: String?

        // 고른 선택지의 번호.
        val number: Int?

        // 고른 것 말고 쓴 글. 고르기만 했으면 없다.
        val words: String?

        init {
            val said: String = InquiryRemark.withoutAnySignature(part.said).trim()
            val first: String = said.lineSequence().first()
            // 첫 줄에 고르고 다음 줄부터 조건을 적을 수 있다.
            val rest: String = InquiryRemark.withoutSignature(part.said).trim().substringAfter('\n', "").trim()
            val chosen: Int? = ChosenOption.find(said, options) ?: stopOption(said, question)
            val leading: Int? = if (chosen == null && '\n' in said) ChosenOption.find(first, options) else null
            stopWord = said.takeIf { chosen == null && GoalObstacle.isStopWord(it) }
            number = chosen ?: leading
            words = if (chosen != null) null else if (leading != null) rest else part.text
        }

        fun isBy(login: String): Boolean = by.equals(login, ignoreCase = true)

        // 다른 사람의 말과 함께 적을 때 쓴다. 번호만으로는 무엇인지 알 수 없어 선택지도 적는다.
        fun describe(isNamed: Boolean): String {
            val chosen: String? = number?.let { "${it}번${options.getOrNull(it - 1)?.let { option -> "($option)" }.orEmpty()}" }
            return (if (isNamed) "$by: " else "") + listOfNotNull(chosen, words).joinToString("\n")
        }

        // 목표를 계속할지 물은 것에 멈추라고만 썼다.
        private fun stopOption(said: String, question: Inquiry): Int? =
            if (needsNumber(question) && GoalObstacle.isStopCommand(said)) (options.indexOf(GoalObstacle.STOP) + 1).takeIf { it > 0 } else null
    }

    companion object {
        // open은 함께 답을 기다리는 질문 모두이고 question도 들어 있다. former는 여기에서 이미 끝난 질문이다.
        // remarks는 답할 수 있는 사람이 쓴 것이고 쓴 차례다. decider는 라벨을 뗀 사람이다. 여러 사람이 썼으면 그 사람의 말로 정한다.
        fun of(question: Inquiry, open: List<Inquiry>, remarks: List<Remark>, decider: String, former: List<Inquiry> = emptyList()): WrittenAnswer {
            val parts: List<AnswerPart> = remarks.flatMap { AnswerPart.of(it, open, former) }
            val others: Set<Long> = open.map { it.id.value }.toSet() - question.id.value
            // 다른 질문의 번호를 적은 것은 이 질문의 답이 아니다.
            val mine: List<AnswerPart> = parts.filter { it.label !in others }
            val last: AnswerPart? = mine.lastOrNull()
            return when {
                mine.any { it.label == question.id.value } -> {
                    // 질문이 여럿이면, 번호를 적지 않은 글은 모든 질문의 조건으로 덧붙인다. 고른 번호는 어느 질문의 것인지 알 수 없다.
                    val (unclear: List<AnswerPart>, clear: List<AnswerPart>) = mine.filter { it.label == question.id.value || it.label == null }
                        .partition { it.label == null && open.size > 1 && Statement(it, question).number != null }
                    // 아직 답하지 않은 질문이 있으면 그 질문에서 다시 묻는다.
                    if (unclear.isNotEmpty() && open.all { asked -> parts.any { it.label == asked.id.value } }) unclear(question, open)
                    else choose(question, clear.map { Statement(it, question) }, decider)
                }
                last == null -> if (remarks.any { AnswerPart.isSkipped(it, open) }) Unusable("`/ade`로 시작하는 댓글과 PR의 코드 줄에 단 댓글은 답변으로 처리하지 않습니다. $REWRITE") else None
                last.label != null -> Unusable("댓글에 적은 번호의 질문이 여기에 없거나 이미 끝났습니다. 현재 답변을 기다리는 질문은 ${labels(open)}입니다. $REWRITE")
                open.size > 1 -> unclear(question, open)
                else -> choose(question, mine.filter { it.label == null }.map { Statement(it, question) }, decider)
            }
        }

        fun tooLong(question: Inquiry): String = "${question.id.label}의 답변은 댓글을 모두 합해 ${InquiryAnswer.MAX_LENGTH}자까지 작성할 수 있습니다. 내용을 줄여 주세요. $REWRITE"

        // 마지막에 고른 번호가 답이다. 따로 쓴 말은 덧붙인 조건이다.
        private fun choose(question: Inquiry, statements: List<Statement>, decider: String): WrittenAnswer {
            val options: List<String> = question.content.options
            val own: List<Statement> = statements.filter { it.isBy(decider) }
            val deciding: List<Statement> = own.ifEmpty { statements }
            // 나누는 agent의 질문에는 멈추라는 선택지가 없을 수 있다. 다른 말과 이으면 멈추라는 답인지 알 수 없게 된다.
            val last: Statement = deciding.last()
            if (question.subject is InquirySubject.Goal && last.stopWord != null) return Given(InquiryChoice.Text(last.stopWord), last.by, last.url)
            val chosen: Statement = deciding.lastOrNull { it.number != null } ?: return if (needsNumber(question)) Unusable(numberNeeded(question)) else write(question, statements, last)
            val number: Int = checkNotNull(chosen.number)
            val after: List<Statement> = deciding.drop(deciding.indexOf(chosen) + 1)
            val picked: Set<Int?> = deciding.filter { it.number != null }.groupBy { it.by }.values.map { it.last().number }.toSet()
            return when {
                number !in 1..options.size -> Unusable("${question.id.label}의 선택지는 1번부터 ${options.size}번까지입니다. 번호를 확인해 주세요. $REWRITE")
                own.isEmpty() && picked.size > 1 -> Unusable("${question.id.label}에 여러 사람이 서로 다른 선택지를 골랐습니다. 결정할 분이 댓글을 작성한 뒤 직접 라벨을 떼 주세요.")
                (listOf(chosen) + after).any { statement -> statement.words?.let { ChosenOption.isDoubtful(it, number, options) } == true } ->
                    Unusable("${question.id.label}에 ${number}번을 고른 뒤 쓴 내용에 선택지의 번호가 또 있어, 어느 선택지를 고른 것인지 확인할 수 없습니다. $REWRITE")
                else -> {
                    val later: Set<Statement> = statements.drop(statements.indexOf(chosen)).toSet()
                    // 정한 사람은 그 앞에 다른 사람이 쓴 글을 보고 골랐다. 그 뒤에 쓴 것은 못 보았을 수 있어 함께 넘긴다.
                    val added: String = statements.filter { it.isBy(chosen.by) || own.isEmpty() || it in later }
                        .mapNotNull { if (it.isBy(chosen.by) || (it.number == number && it.words == null)) it.words else it.describe(isNamed = true) }.joinToString("\n\n")
                    val isFitting: Boolean = AnswerText.join(options[number - 1], added).length <= InquiryAnswer.MAX_LENGTH
                    if (isFitting) Given(InquiryChoice.Option(number, added.ifBlank { null }), chosen.by, chosen.url) else Unusable(tooLong(question))
                }
            }
        }

        // 고른 번호 없이 글로만 답했다. 일부를 빼면 뜻이 달라질 수 있어, 길면 받지 않는다.
        private fun write(question: Inquiry, statements: List<Statement>, last: Statement): WrittenAnswer {
            val isShared: Boolean = statements.any { !it.isBy(last.by) }
            val text: String = statements.joinToString("\n\n") { it.describe(isShared) }
            return if (text.length <= InquiryAnswer.MAX_LENGTH) Given(InquiryChoice.Text(text), last.by, last.url) else Unusable(tooLong(question))
        }

        // 서버가 목표를 계속할지 물은 것. 글로만 답하면 멈추라는 뜻이어도 계속하게 된다.
        private fun needsNumber(question: Inquiry): Boolean = question.subject is InquirySubject.Goal && GoalObstacle.isAskedByServer(question.content.question)

        private fun numberNeeded(question: Inquiry): String =
            "${question.id.label}은 목표를 계속할지 정하는 질문이라 선택지의 번호가 필요합니다. 번호를 적고, 조건이 있으면 다음 줄에 함께 적어 주세요. $REWRITE"

        private fun unclear(question: Inquiry, open: List<Inquiry>) =
            Unusable("답변을 기다리는 질문이 여러 개(${labels(open)})라 어느 질문에 대한 답변인지 확인할 수 없습니다. `${question.id.label} 답변 내용`처럼 질문의 번호를 앞에 적어 주세요. $REWRITE")

        private fun labels(open: List<Inquiry>): String = open.joinToString(", ") { it.id.label }

        // 받지 않은 댓글은 다시 읽지 않는다(NeedsHumanLabel.readUntil).
        private const val REWRITE = "이전 댓글은 다시 읽지 않으므로 답변 전체를 댓글로 새로 작성해 주세요."
    }
}

// 댓글에서 질문 하나에 답한 부분. 줄마다 "Q12 …", "Q13 …"처럼 적었으면 나눈다.
class AnswerPart private constructor(
    // 앞에 적은 질문의 번호.
    val label: Long?,
    // 번호를 뺀 글. 인용한 줄도 들어 있다.
    val text: String,
    val remark: Remark,
) {
    // 직접 쓴 글. "Quote reply"로 답하면 질문이 인용으로 앞에 붙는다.
    val said: String = withoutQuotes(text).ifEmpty { text }

    companion object {
        fun of(remark: Remark, open: List<Inquiry>, former: List<Inquiry>): List<AnswerPart> = if (isSkipped(remark, open)) emptyList() else split(remark, open, former)

        // 줄에 단 댓글은 코드를 두고 한 말이고, "/ade"로 시작하면 질문의 답일 때만 읽는다. 나머지는 새로 시킨 일이다(IssueRequestSubmitter).
        fun isSkipped(remark: Remark, open: List<Inquiry>): Boolean {
            if (remark.line != null) return true
            if (!remark.isRequest) return false
            val text: String = InquiryRemark.bodyOf(remark)
            return !BARE_NUMBER.matches(InquiryRemark.withoutAnySignature(text)) && open.none { it.id.value == InquiryRemark.splitLabel(text)?.first }
        }

        private fun split(remark: Remark, open: List<Inquiry>, former: List<Inquiry>): List<AnswerPart> {
            val text: String = InquiryRemark.bodyOf(remark)
            if (text.isEmpty()) return emptyList()
            val lines: List<String> = text.lines()
            val asked: Set<Long> = open.map { it.id.value }.toSet()
            val starts: List<Int> = lines.indices.filter { InquiryRemark.splitLabel(lines[it])?.first in asked }
            if (starts.isEmpty()) return listOfNotNull(readWhole(remark, text, former))
            val before: String = lines.take(starts.first()).joinToString("\n").trim()
            val quotes: String = if (withoutQuotes(before).isEmpty()) before else ""
            val parts: List<AnswerPart> = starts.mapIndexed { index, start ->
                val (label: Long, rest: String) = checkNotNull(InquiryRemark.splitLabel(lines.subList(start, starts.getOrElse(index + 1) { lines.size }).joinToString("\n").trim()))
                // 인용만 하고 답했으면 그 인용이 있어야 무슨 말인지 알 수 있다.
                AnswerPart(label, if (index == 0 && quotes.isNotEmpty() && rest.isNotEmpty()) "$quotes\n\n$rest" else rest, remark)
            }
            val lead: AnswerPart? = if (quotes.isEmpty() && before.isNotEmpty()) AnswerPart(null, before, remark) else null
            return (listOfNotNull(lead) + parts).filter { it.text.isNotEmpty() }
        }

        // 여기에서 기다리는 질문의 번호를 적지 않았다.
        private fun readWhole(remark: Remark, text: String, former: List<Inquiry>): AnswerPart? {
            val (label: Long, rest: String) = InquiryRemark.splitLabel(withoutQuotes(text)) ?: return AnswerPart(null, text, remark)
            val ended: Inquiry = former.find { it.id.value == label } ?: return AnswerPart(label, rest, remark)
            // 이미 끝난 질문에 답한 것이다.
            if (ended.closedAt?.isBefore(remark.writtenAt) != true) return null
            // 끝난 뒤에 썼으면 "Q11과 같은 방식으로 해 주세요"처럼 그 질문을 말하는 글이다. 번호만 적었으면 질문을 잘못 적은 것이다.
            return if (BARE_NUMBER.matches(InquiryRemark.withoutAnySignature(rest))) AnswerPart(label, rest, remark) else AnswerPart(null, text, remark)
        }

        private fun withoutQuotes(text: String): String = text.lines().filterNot { it.trimStart().startsWith(">") }.joinToString("\n").trim()

        private val BARE_NUMBER = Regex("(?:[Qq][0-9]+[.,:)]?\\s+)?[0-9]+번?")
    }
}
