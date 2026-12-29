package com.ade.domain

// 사람이 쓴 글에서 고른 선택지의 번호를 읽는다. 하나를 고른다는 말뿐일 때만 읽는다. "2번은 안 됩니다"처럼 다른 뜻이 있을 수 있으면 읽지 않는다.
object ChosenOption {
    // 없는 선택지의 번호일 수도 있다.
    fun find(text: String, options: List<String>): Int? {
        val said: String = text.trim()
        if (options.isEmpty() || said.length > MAX_LENGTH) return null
        val number: String? = (NUMBER.matchEntire(said) ?: SENTENCE.matchEntire(said))?.groupValues?.get(1)
        if (number != null) return number.toIntOrNull() ?: Int.MAX_VALUE
        // 질문에 적힌 선택지를 옮겨 적었다. 예: "2. 모든 화면을 고칩니다. (추천)"
        val copied: MatchResult = checkNotNull(COPIED.matchEntire(said))
        val index: Int = options.indexOf(copied.groupValues[2])
        return (index + 1).takeIf { index >= 0 && (copied.groupValues[1].isEmpty() || copied.groupValues[1] == "$it") }
    }

    // 고른 뒤에 쓴 글이 다른 선택지를 말하거나 고른 것을 물리는지. 그러면 무엇을 고른 것인지 알 수 없다.
    fun isDoubtful(text: String, chosen: Int, options: List<String>): Boolean = text.lines().any { find(it, options) != null } || text.split(SENTENCE_END).any { sentence ->
        MENTION.findAll(sentence).mapNotNull { it.groupValues[1].toIntOrNull() }.any { it in 1..options.size && (it != chosen || NEGATION.containsMatchIn(sentence)) }
    }

    // 선택지의 길이(300자)에 번호와 추천 표시를 더한 것보다 길다.
    private const val MAX_LENGTH = 330

    private val NUMBER = Regex("""([0-9]+)\s*번?\s*[.)]?""")
    private const val DO = """(?:해\s*(?:주세요|줘요?|주십시오)|해요?|합니다|하겠습니다|하세요|하시죠|합시다|하죠|하자|할게요|부탁(?:드립니다|드려요|합니다|해요))"""
    private const val GOOD = """좋(?:겠습니다|겠어요|겠네요|습니다|아요|네요|을 것 같(?:습니다|아요|네요))"""
    private const val GO = """(?:가겠습니다|갑시다|가시죠|가죠|가자|갈게요|고릅니다|고르겠습니다|골랐습니다|입니다|이에요|이요|요)"""
    private val SENTENCE = Regex("""([0-9]+)\s*번(?:\s*선택지)?(?:으로|로|을|를|이|가)?\s*(?:(?:진행|선택|결정)?\s*$DO?|$GOOD|$GO)[\s.!~]*""")
    private val COPIED = Regex("""(?:([0-9]+)\s*[.)]\s*)?(.*?)(?:\s*\(추천\))?""", RegexOption.DOT_MATCHES_ALL)

    // "2번만 다시 시도", "3번째"는 선택지가 아니라 횟수다.
    private val MENTION = Regex("""([0-9]+)\s*번(?!째|만|씩|까지|\s*이상|\s*이하|\s*더|\s*다시|\s*반복|\s*시도|\s*재시도)""")
    private val NEGATION = Regex("""안\s|않|아니|아닙|아닌|말고|마세요|마십시오|말아|취소|반대|제외|빼고""")
    private val SENTENCE_END = Regex("""[.!?\n]""")
}
