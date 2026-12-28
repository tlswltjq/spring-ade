package com.ade.domain

// 댓글의 맨 앞에 적은 순서. 예: "#12, #13 뒤에". 번호와 이음말을 하나씩 읽어 나간다. 정규식 하나로 읽으면 번호가 많은 댓글에서 StackOverflowError가 난다.
class PriorOrder private constructor(
    // 먼저 끝나야 할 이슈나 PR의 번호. 순서를 적지 않았으면 비어 있다.
    val numbers: Set<Int>,
    // 순서를 뺀 나머지.
    val rest: String,
) {
    // 순서를 적으려던 것인데 읽지 못했다. 번호로 시작하고, 그 번호와 "뒤에" 사이에 순서를 적을 때 쓰는 말만 있다. 예: "#12가 끝난 뒤에"
    // 다른 말이 있으면 지시다. 예: "#12 화면 뒤에 버튼을 넣는다"
    val hasUnread: Boolean by lazy { looksLikeOrder(rest) }

    companion object {
        private const val MARKS = """\s,，、/·ㆍ・&+"""
        private const val WORDS = "(?:그리고|이랑|랑|하고|와|과|및)"

        // int를 넘는 번호는 읽지 않는다.
        private const val NUMBER = """(\d{1,9})(?!\d)"""
        private val FIRST = Regex("#$NUMBER")

        // 이어지는 번호. "#"을 빼려면 빈칸이 아닌 것으로 나눠야 한다. 예: "#12, 13", "#12와 13"
        // 되짚지 않게 한다(+). 없으면 빈칸이 길게 이어진 댓글에서 끝나지 않는다.
        private val NEXT = Regex("[$MARKS]*+$WORDS?+[$MARKS]*+#$NUMBER")
        private val NEXT_BARE = Regex("""\s*+(?:[$MARKS&&[^\s]][$MARKS]*+$WORDS?+|$WORDS)[$MARKS]*+$NUMBER""")

        // 순서를 이어 적은 것의 첫 번호. 예: "#12 뒤에, #13 뒤에"
        private val AGAIN = Regex("[$MARKS]*+$WORDS?+[$MARKS]*+#?$NUMBER")
        private val END = Regex("""[$MARKS]*+뒤에[,.:;!]?(?=\s|$)""")

        fun of(text: String): PriorOrder {
            val numbers: MutableSet<Int> = linkedSetOf()
            var end = 0
            var first: MatchResult? = FIRST.matchAt(text, 0)
            while (first != null) {
                val found: MutableList<Int> = mutableListOf()
                var next: MatchResult? = first
                var at: Int = end
                while (next != null) {
                    found += next.groupValues[1].toInt()
                    at = next.range.last + 1
                    next = NEXT.matchAt(text, at) ?: NEXT_BARE.matchAt(text, at)
                }
                // "뒤에"로 끝나지 않으면 순서가 아니다. 앞에서 읽은 데까지만 순서다.
                end = (END.matchAt(text, at) ?: break).range.last + 1
                numbers += found
                first = AGAIN.matchAt(text, end)
            }
            return PriorOrder(numbers, text.substring(end).trim())
        }

        private val LINK = Regex("""[$MARKS~\-–]++|#?\d++|\([^()\n]{0,100}+\)|(?:그리고|또는|혹은|이랑|랑|하고|와|과|및|이나|의|번|이슈|작업|PR|pr|둘|모두|전부|다|먼저)""")
        private val PARTICLE = Regex("[이가은는을를도]")
        private val ENDED = Regex("끝난|끝나고|끝낸|끝내고|(?:완료|종료|병합|머지)(?:하고|되고|한|된)?+|닫힌|닫은")
        private val AFTER = Regex("""뒤에(?=[\s,.:;!]|$)""")

        private fun looksLikeOrder(text: String): Boolean {
            if (!text.startsWith('#') || text.getOrNull(1)?.isDigit() != true) return false
            var at = 0
            // "#12를 뒤에 둔다"는 지시고 "#12를 병합한 뒤에"는 순서다.
            var needsEnded = false
            while (AFTER.matchAt(text, at) == null) {
                val link: MatchResult? = LINK.matchAt(text, at)
                val ended: MatchResult? = if (link == null) ENDED.matchAt(text, at) else null
                val particle: MatchResult? = if (link == null && ended == null) PARTICLE.matchAt(text, at) else null
                if (ended != null) needsEnded = false
                if (particle != null) needsEnded = true
                at = (link ?: ended ?: particle ?: return false).range.last + 1
            }
            return !needsEnded
        }
    }
}
