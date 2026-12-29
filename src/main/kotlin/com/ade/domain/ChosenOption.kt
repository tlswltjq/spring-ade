package com.ade.domain

// 사람이 쓴 글에서 고른 선택지의 번호를 읽는다. 하나를 고른다는 말뿐일 때만 읽는다. "2번은 안 됩니다"처럼 다른 뜻이 있을 수 있으면 읽지 않는다.
object ChosenOption {
    // 없는 선택지의 번호일 수도 있다.
    fun find(text: String, options: List<String>): Int? {
        val said: String = bare(text)
        if (options.isEmpty() || said.length > MAX_LENGTH) return null
        val number: String? = (NUMBER.matchEntire(said) ?: SENTENCE.matchEntire(said))?.groupValues?.get(1)
        // 선택지의 글이 "3번"이면 셋째를 고른 것인지 그 글을 옮겨 적은 것인지 알 수 없다.
        if (number != null) return (number.toIntOrNull() ?: Int.MAX_VALUE).takeUnless { chosen -> options.withIndex().any { (index, option) -> index != chosen - 1 && NUMBER.matchEntire(option)?.groupValues?.get(1)?.toIntOrNull() == chosen } }
        // 질문에 적힌 선택지를 옮겨 적었다. 예: "2. 모든 화면을 고칩니다. (추천)"
        val copied: MatchResult = checkNotNull(COPIED.matchEntire(said))
        val index: Int = options.indexOf(copied.groupValues[2])
        return (index + 1).takeIf { index >= 0 && (copied.groupValues[1].isEmpty() || copied.groupValues[1] == "$it") }
    }

    // 고른 뒤에 쓴 글이 다른 선택지를 말하거나 고른 것을 물리는지. 그러면 무엇을 고른 것인지 알 수 없다. 모든 표현을 알아볼 수는 없어, 글은 늘 답에 함께 남긴다.
    fun isDoubtful(text: String, chosen: Int, options: List<String>): Boolean {
        if (text.lines().any { find(it, options) != null }) return true
        val others: List<String> = options.filterIndexed { index, _ -> index != chosen - 1 }.map { squeeze(it) }
        return text.split(SENTENCE_END).map { it.trim() }.any { sentence ->
            val squeezed: String = squeeze(sentence)
            others.any { squeezed == it || (it.length >= MIN_COPIED && squeezed.startsWith(it)) } || WITHDRAWN.containsMatchIn(sentence) ||
                findNumbers(sentence).any { it in 1..options.size && (it != chosen || OBJECTED.containsMatchIn(sentence)) }
        }
    }

    // 인사말뿐이라 답에 남길 것이 없는지.
    fun isCourtesy(text: String): Boolean = text.length <= MAX_LENGTH && bare(text).isEmpty()

    // 꾸민 표시와 끝의 인사말을 뗀 것. 예: "`2`", "**2번**", "2번으로 해 주세요. 감사합니다."
    private fun bare(text: String): String {
        val said: String = text.trim()
        return if (said.length > MAX_LENGTH) said else said.replace(COURTESY, "").trim { it.isWhitespace() || it in MARKS }
    }

    private fun squeeze(text: String): String = text.filterNot { it.isWhitespace() || it == '.' }

    private fun findNumbers(sentence: String): List<Int> =
        listOf(MENTION, SWITCH).flatMap { pattern -> pattern.findAll(sentence).mapNotNull { it.groupValues[1].toIntOrNull() } } +
            ORDINAL.findAll(sentence).map { ORDINALS.indexOf(it.groupValues[1]) + 1 }

    // 선택지의 길이(300자)에 번호와 추천 표시를 더한 것보다 길다.
    private const val MAX_LENGTH = 330

    // 짧은 선택지의 글은 다른 말에도 들어 있을 수 있다.
    private const val MIN_COPIED = 6
    private const val MARKS = "`*\"'“”‘’"

    private val NUMBER = Regex("""([0-9]+)\s*번?\s*[.)]?""")
    private const val DO = """(?:해\s*(?:주세요|줘요?|주십시오)|해요?|합니다|하겠습니다|하세요|하시죠|합시다|하죠|하자|할게요|부탁(?:드립니다|드려요|합니다|해요))"""
    private const val GOOD = """좋(?:겠습니다|겠어요|겠네요|습니다|아요|네요|을 것 같(?:습니다|아요|네요))"""
    private const val GO = """(?:가겠습니다|갑시다|가시죠|가죠|가자|갈게요|고릅니다|고르겠습니다|골랐습니다|입니다|이에요|이요|요)"""
    private val SENTENCE = Regex("""([0-9]+)\s*번(?:\s*선택지)?(?:으로|로|을|를|이|가)?\s*(?:(?:진행|선택|결정)?\s*$DO?|$GOOD|$GO)[\s.!~]*""")
    private val COPIED = Regex("""(?:([0-9]+)\s*[.)]\s*)?(.*?)(?:\s*\(추천\))?""", RegexOption.DOT_MATCHES_ALL)
    private val COURTESY = Regex("""(?:(?<=[\s.!~,])|^)(?:감사합니다|감사해요|감사드립니다|고맙습니다|고마워요|수고하세요|수고하십시오|수고하셨습니다)[\s.!~]*$""")

    // "2번만 다시 시도", "3번째"는 선택지가 아니라 횟수다.
    private val MENTION = Regex("""(?<![0-9])([0-9]{1,4}) ?번(?!째|만|씩|까지| ?이상| ?이하| ?더| ?다시| ?반복| ?시도| ?재시도)""")

    // "2로 할게요", "2가 낫겠네요".
    private val SWITCH = Regex("""(?<![0-9A-Za-z.\-])([0-9]{1,4})(?:으?로|이|가|은|는|을|를)(?=\s|$)""")
    private val ORDINALS: List<String> = listOf("첫", "두", "세", "네")
    private val ORDINAL = Regex("""(첫|두|세|네) ?번째(?: ?(?:선택지|방안|옵션|안|것|거|걸)|로|가|를|는)""")
    private val OBJECTED = Regex("""안\s|안[되돼됩된]|않|아니|아닙|아닌|말고|마세요|마십시오|말아|말자|맙시다|하지 ?마|못|취소|반대|제외|빼|별로|싫|나쁘|나쁩|보류|무시""")

    // 고른 것을 물리거나 미루는 말로 시작하는 문장과, 앞의 답을 고치는 말.
    private val WITHDRAWN = Regex(
        """^(?:아니(?:요|오|다|에요)?(?=[\s,]|$)|안 ?[되돼됩된될]|(?:반대|취소|보류|철회|무시|중단|중지)(?:합|해|하|할|입|$)|멈[추춰]|그만|기다려|잠깐|잠시|잘못 |실수|별로|둘 다|셋 다|모두 별로|잊어|다시 (?:생각|검토|고민|설계)|생각해 보|(?:아직|이대로|그대로)? ?(?:진행|시작|작업) ?하지 ?[마말])""" +
            """|(?:답|답변|댓글|선택|번호)(?:은|는|을|를)? ?(?:무시|취소|철회|정정|잘못|잊어|바꾸|바꿀|바꿉)|정정합|번복""",
    )
    private val SENTENCE_END = Regex("""[.!?\n]""")
}
