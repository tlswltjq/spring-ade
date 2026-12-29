package com.ade.domain

// 질문 하나에 답한 말. 고른 것과 그 밖에 쓴 글로 나눈다.
class AnswerStatement(part: AnswerPart, question: Inquiry) {
    val by: String = part.remark.author.login
    val url: String = part.remark.url
    private val options: List<String> = question.content.options

    // 고른 선택지의 번호.
    val number: Int?

    // 나누는 agent의 질문에는 멈추라는 선택지가 없을 수 있다. 그때 멈추라고만 쓴 말.
    val stopWord: String?

    // 고른 것 말고 쓴 글. 고르기만 했으면 없다.
    val words: String?

    init {
        val written: String = InquiryRemark.withoutSignature(part.said).trim()
        val said: String = InquiryRemark.withoutAnySignature(written).trim()
        val whole: Int? = numberOf(said, question)
        // 첫 줄에 고르고 다음 줄부터 조건을 적을 수 있다.
        val first: String = said.lineSequence().first()
        val leading: Int? = if (whole == null && first != said) numberOf(first, question) else null
        stopWord = if (whole ?: leading != null) null else listOf(said, first).find { question.subject is InquirySubject.Goal && GoalObstacle.isStopWord(it) }
        number = whole ?: leading
        words = when {
            // "---" 아래에 기울임꼴로 쓴 것은 서명으로 보지만, 조건일 수도 있다.
            whole != null || stopWord == said -> written.removePrefix(said).lines().filterNot { it.isBlank() || RULE.matches(it) || SIGNATURE.containsMatchIn(it) }.joinToString("\n") { it.trim() }
            leading != null || stopWord != null -> restOf(part.text)
            else -> part.text
        }.takeUnless { ChosenOption.isCourtesy(it) }
    }

    val isDecision: Boolean get() = number != null || stopWord != null
    val decision: Any? get() = number ?: stopWord?.let { GoalObstacle.STOP }
    val isEmpty: Boolean get() = !isDecision && words == null

    // 답을 나중에 하겠다는 말뿐인지.
    val isDeferral: Boolean get() = !isDecision && words.orEmpty().let { it.length <= MAX_DEFERRAL && DEFERRAL.containsMatchIn(it) }

    // 목표를 멈추라는 뜻일 수 있는 말. 넓게 찾는다. 다시 묻는 것은 댓글 하나로 끝나지만, 놓치면 멈추라는 목표를 계속한다.
    val stopPhrase: String? get() = stopWord ?: words?.let { STOPPING.find(it)?.value?.trim() }
    val mentionsStop: Boolean get() = stopPhrase != null

    // 번호만 썼는데 순서인지 선택지의 글인지 알 수 없는지.
    val isAmbiguous: Boolean get() = !isDecision && words?.let { ChosenOption.isAmbiguous(it, options) } == true
    private val isStop: Boolean get() = stopWord != null || (number != null && options.getOrNull(number - 1) == GoalObstacle.STOP)

    fun isBy(login: String): Boolean = by.equals(login, ignoreCase = true)

    // 목표를 두고 chosen과 다르게 읽힐 수 있는 말을 썼는지. 멈추라는 말만 쓴 답에는 다른 말을 더하지 못한다.
    fun contradicts(chosen: AnswerStatement): Boolean = when {
        // 정한 사람이 보지 못했을 수 있는, 다른 사람의 반대다.
        !isBy(chosen.by) && isDecision && isStop != chosen.isStop -> true
        chosen.stopWord != null -> words != null
        chosen.isStop -> words?.let { CARRYING_ON.containsMatchIn(it) } == true
        else -> words != null && mentionsStop
    }

    // 다른 사람의 말과 함께 적을 때 쓴다. 번호만으로는 무엇인지 알 수 없어 선택지도 적는다.
    fun describe(isNamed: Boolean): String {
        val chosen: String? = number?.let { "${it}번${options.getOrNull(it - 1)?.let { option -> "($option)" }.orEmpty()}" } ?: stopWord
        return (if (isNamed) "$by: " else "") + listOfNotNull(chosen, words).joinToString("\n")
    }

    private fun numberOf(text: String, question: Inquiry): Int? {
        // 다른 질문의 번호는 떼지 않는다. 그 질문에 고른 것을 이 질문의 답으로 읽게 된다.
        val said: String = text.removePrefix(NAME.find(text)?.takeIf { it.groupValues[1] == "${question.id.value}" }?.value.orEmpty()).replaceFirst(LABEL, "")
        // 목표를 계속할지 서버가 물은 것에 멈추라고만 썼다.
        val stop: Int = if (needsNumber(question) && GoalObstacle.isStopCommand(said)) options.indexOf(GoalObstacle.STOP) + 1 else 0
        return ChosenOption.find(said, options) ?: stop.takeIf { it > 0 }
    }

    // 고른 줄 다음에 쓴 글. 인용한 줄이 있어야 뜻을 아는 말일 수 있어 함께 남긴다.
    private fun restOf(text: String): String {
        val lines: List<String> = InquiryRemark.withoutSignature(text).lines()
        val rest: String = lines.drop(lines.indexOfFirst { it.isNotBlank() && !AnswerPart.isQuote(it) } + 1).joinToString("\n").trim()
        return if (AnswerPart.withoutQuotes(rest).isEmpty()) "" else rest
    }

    companion object {
        // 서버가 목표를 계속할지 물은 것. 글로만 답하면 멈추라는 뜻이어도 계속하게 된다.
        fun needsNumber(question: Inquiry): Boolean = question.subject is InquirySubject.Goal && GoalObstacle.isAskedByServer(question.content.question)

        private const val MAX_DEFERRAL = 100
        private val DEFERRAL = Regex(
            """(?:나중에|추후|이따|내일|모레|다음에|다음 ?주|조금 ?뒤|잠시 ?뒤|잠시 ?후|(?:생각|검토|확인|논의|고민|상의|협의|이야기|얘기)(?:해 ?보고|하고|해서|한 ?뒤|한 ?다음| ?후)에?)[^\n]{0,30}(?:답|말씀|정하|정할|결정|알려(?! ?(?:주세요|주십|줘|야))|회신|댓글|남기|남길)""" +
                """|(?:확인|검토|논의|고민|생각|상의|협의|파악)(?:하는|해 ?보는)? ?중(?:입니다|이에요|이요|[\s.!~]*$)""",
        )

        private val NAME = Regex("""^[Qq]([0-9]{1,19})(?![0-9])""")

        // "Q12는 2번", "Q12의 답은 2번", "Q12 : 2"에서 질문의 번호를 떼고 남은 앞부분.
        private val LABEL = Regex("""^\s*(?:의 답변?)?(?:은|는|:)?\s*""")
        private val RULE = Regex("""\s*-{3,}\s*""")
        private val SIGNATURE = Regex("""작성(?:했|한|함|됨|됐|됩|자)|대신 ?(?:작성|답|남|썼|올)|드림|올림|보냄|서명|\bby\b|\bvia\b|written|generated|sent|signed|\bbot\b|Claude|Codex|Copilot|assistant""", RegexOption.IGNORE_CASE)

        // "취소 버튼"처럼 무엇의 이름으로 쓴 것은 넣지 않는다.
        private val STOPPING = Regex(
            """멈[추춰춥출춘춤]\S*|그만\S*|포기\S*|보류\S*|철회\S*|여기까지\S*|끝[내낼냅낸]\S*|(?:여기서|이대로|이만)[^\n]{0,10}마무리\S*|이만[\s.!~]*$|\bstop\b|\bcancel\b|(?:더|이상|계속|진행|아직|이제|굳이)\S* ?(?:안 ?하|안 ?해|하지 ?[마말않]|필요 ?없)\S*|필요 ?없\S*|""" +
                """(?:중단|중지|정지|종료|취소)(?: ?(?:[하해했할합시요이로]|부탁|바랍)\S*|(?=[\s.!~]*$))|아닙니다|아니[요오에]\S*|잠[깐시]만|됐습니다|됐어요""",
            setOf(RegexOption.IGNORE_CASE, RegexOption.MULTILINE),
        )
        private val CARRYING_ON = Regex("""계속|진행|이어서""")
    }
}
