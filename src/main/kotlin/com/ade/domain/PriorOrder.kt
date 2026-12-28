package com.ade.domain

// 댓글의 맨 앞에 적은 순서. 예: "#12, #13 뒤에". 번호와 이음말을 하나씩 읽어 나간다. 정규식 하나로 읽으면 번호가 많은 댓글에서 StackOverflowError가 난다.
class PriorOrder private constructor(
    // 먼저 끝나야 할 이슈나 PR의 번호. 순서를 적지 않았으면 비어 있다.
    val numbers: Set<Int>,
    // 순서를 뺀 나머지.
    val rest: String,
    // 순서 뒤에서 줄을 바꿨다. 되묻는 글이 이렇게 쓰라고 알려 주므로, 나머지는 무엇이든 지시다.
    private val endsLine: Boolean,
) {
    // 순서인지 지시인지 알 수 없다. 짐작하지 않고 다시 쓰게 한다. 나머지가 순서를 적으려던 것 같거나, 읽은 순서가 자리를 가리킨 말일 수 있다. 예: "#12가 끝난 뒤에", "#12 뒤에 있는 버튼을 지운다"
    val hasUnread: Boolean by lazy { !endsLine && (looksLikeOrder(rest) || (numbers.isNotEmpty() && PLACED.matchesAt(rest, 0))) }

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

        // 순서를 이어 적은 것의 첫 번호. 예: "#12 뒤에, #13 뒤에". 빈칸만으로는 잇지 않는다. "#12 뒤에 #13 뒤에 있는 버튼"의 #13은 지시일 수 있다.
        private val AGAIN = Regex("""[^\S\n]*+(?:[$MARKS&&[^ \t]][$MARKS]*+$WORDS?+|$WORDS)[$MARKS]*+#?$NUMBER""")

        // 쉼표는 남겨 두어 AGAIN이 본다.
        private val END = Regex("""[$MARKS]*+뒤에[.:;!]?(?=,?(?:\s|$))""")

        private val LINE_END = Regex(""",?[^\S\n]*+\n""")

        fun of(text: String): PriorOrder {
            val numbers: MutableSet<Int> = linkedSetOf()
            var end = 0
            var endsLine = false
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
                val ended: Int = (END.matchAt(text, at) ?: break).range.last + 1
                // 다음 줄은 그 줄에 순서만 있을 때만 잇는다. "#13 뒤에 있는 버튼을 지운다"나 "#13 뒤에 버튼을 넣는다"는 지시다.
                if (endsLine && !LINE_END.matchesAt(text, ended) && text.substring(ended).isNotBlank()) break
                end = ended
                endsLine = LINE_END.matchesAt(text, end)
                numbers += found
                first = AGAIN.matchAt(text, end)
            }
            return PriorOrder(numbers, if (end == 0) text.trim() else text.substring(end).removePrefix(",").trim(), endsLine)
        }

        // 자리를 가리키는 말. "뒤에" 바로 다음에 오면 지시일 수 있다.
        private val PLACED = Regex("[^\\S\\n]*+(?:있는|있던|붙은|붙는|놓인|남은|남는|숨은|생긴|생기는|나온|나오는|온|오는|뜨는)\\s")

        // 아래는 순서를 적으려던 것인지 짐작할 때만 쓴다. 번호로 시작하고, 순서를 적을 때 쓰는 말만 지나 순서를 맺는 말이 오면 그렇게 본다. 다른 말이 있으면 지시다. 예: "#12 화면 뒤에 버튼을 넣는다"
        private val NUMBERED = Regex("""#\d++|https?://github\.com/[^\s/]++/[^\s/]++/(?:issues|pull)/\d++""")
        private val LINK = Regex("""[$MARKS~\-–;:*_`()\[\]]++|\d++|(?:그리고|또는|혹은|이랑|랑|하고|와|과|및|이나|나|의|번|이슈|작업|둘|모두|전부|다|먼저|완전히)|(?i:and|or|issue|pr)""")

        // 번호 뒤에 붙인 설명. 예: "#12(로그인 고치기)"
        private val NOTE = Regex("""\([^()\n]{0,100}+\)""")
        private val PARTICLE = Regex("[이가은는을를도]")

        // 앞의 작업이 끝났다는 말. "된"처럼 이어지는 말도 하나씩 읽는다. 예: "병합이 된"
        private val ENDED = Regex("끝난|끝낸|끝내고|닫힌|닫은|마친|완료|종료|병합|머지|(?i:merged?)|해결|처리|반영|된|한")

        // 이 말만으로 앞의 작업이 끝나기를 기다린다는 뜻이다.
        private val WHEN_ENDED = Regex("(?:(?:끝나|되)(?:면|고(?:나서|나면)?)|닫히면)(?![가-힣])")
        private val AFTER = Regex("(?:뒤에|후에|이후에|다음에)요?(?![가-힣\\w])")

        // 끝났다는 말이 앞에 있을 때만 본다. "#12 다음 화면"은 지시다.
        private val AFTER_ENDED = Regex("(?:뒤|이후|후|다음)(?:에는)?(?![가-힣\\w])")

        private fun looksLikeOrder(text: String): Boolean {
            var at = 0
            var hasNumber = false
            // "#12를 뒤에 둔다"는 지시고 "#12를 병합한 뒤에"는 순서다.
            var needsEnded = false
            var ended = false
            while (true) {
                if (WHEN_ENDED.matchesAt(text, at)) return hasNumber
                if (AFTER.matchesAt(text, at) || (ended && AFTER_ENDED.matchesAt(text, at))) return hasNumber && !needsEnded
                val number: MatchResult? = NUMBERED.matchAt(text, at)
                val finish: MatchResult? = if (number == null) ENDED.matchAt(text, at) else null
                val link: MatchResult? = if (number == null && finish == null) (if (hasNumber) NOTE.matchAt(text, at) else null) ?: LINK.matchAt(text, at) else null
                val particle: MatchResult? = if (number == null && finish == null && link == null) PARTICLE.matchAt(text, at) else null
                hasNumber = hasNumber || number != null
                if (finish != null) {
                    ended = true
                    needsEnded = false
                }
                if (particle != null) needsEnded = true
                at = (number ?: finish ?: link ?: particle ?: return false).range.last + 1
            }
        }
    }
}
