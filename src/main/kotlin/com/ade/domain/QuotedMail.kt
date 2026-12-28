package com.ade.domain

// GitHub의 알림에 email로 답하면 누가 언제 썼다는 줄과 받은 글이 뒤에 붙는다. 그 줄이 있을 때만 뗀다. 사람이 인용해 적은 것은 쓴 글의 일부다.
object QuotedMail {
    fun remove(text: String): String {
        val lines: List<String> = text.lines()
        val quoted: Int = lines.indexOfFirst { it.startsWith(">") }
        if (quoted <= 0 || lines.drop(quoted).any { it.isNotBlank() && !it.startsWith(">") }) return text
        val written: String = lines.take(quoted).joinToString("\n").trimEnd()
        // iPhone은 그 줄도 인용으로 적는다. 긴 줄에서는 정규식이 끝나지 않아 보지 않는다.
        if (lines[quoted].length <= MAX_HEADER && HEADER.matches("\n" + lines[quoted].removePrefix(">").trim())) return written
        // 앞에 쓴 말이 없으면 그 줄부터 시작한다.
        val header: MatchResult = HEADER.find("\n$written".takeLast(MAX_HEADER)) ?: return text
        return "\n$written".dropLast(header.value.length).trim()
    }

    // "On Sat, Dec 27, 2026 at 5:00 PM ... wrote:", "2026년 12월 27일 (일) 오후 5:00, ...님이 작성:". 길면 두 줄이 된다. 사람이 쓴 날짜와 가리려고 시각까지 본다.
    private val HEADER = Regex("""\n[ \t]*(?:On [^\n]*\d{4}|\d{4}[년.\-/])[^\n]*\d{1,2}:\d{2}[^\n]*(?:\n[^\n]*)?(?:wrote|작성):$""")
    private const val MAX_HEADER = 500
}
