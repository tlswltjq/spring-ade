package com.ade.domain

// agent가 응답에 정한 이름의 code block으로 적은 답을 찾는다(AgentNoChange, AgentFinding). 이름을 조금 다르게 적거나 닫지 않았어도 찾는다.
// name은 이름의 정규식이다.
class AgentBlocks(name: String) {
    // 여는 줄. 이름 뒤에 바로 적은 글도 읽는다.
    private val opening = Regex("""$LINE_START(?:`{3,}+|~{3,}+)[ \t]{0,9}+(?:json[ \t]{1,9}+)?$name(?![\w-])(.*)""", RegexOption.IGNORE_CASE)

    // 여는 줄부터 닫는 줄까지. 한 줄에 다 적었으면 그 줄이다. 다른 code block 안에 있는 것은 예로 든 것이라 찾지 않는다. 뺄 것이 없으면 빈 범위다.
    fun find(lines: List<String>): List<IntRange> {
        val found: MutableList<IntRange> = mutableListOf()
        var index = 0
        while (index < lines.size) {
            val start: Int = index++
            val (mark: String, info: String) = FENCE_LINE.matchEntire(lines[start])?.destructured ?: continue
            if (opening.matches(lines[start])) {
                val end: Int = if (mark.take(3) in info) start else findEnd(lines, start, mark)
                found += start..end
                index = maxOf(index, end + 1)
            } else if (mark.startsWith('~') || '`' !in info) {
                // 여는 줄에 backtick이 더 있으면 code block이 아니다.
                while (index < lines.size && !closes(lines[index], mark)) index++
                index++
            }
        }
        return found
    }

    // 찾은 block 안의 글. 여는 줄에서는 이름의 뒤부터다.
    fun textOf(lines: List<String>, block: IntRange): String {
        val first: String = checkNotNull(opening.matchEntire(lines[block.first])).groupValues[1]
        return (listOf(first) + lines.slice(block.first + 1..block.last)).joinToString("\n")
    }

    // 닫지 않았으면 JSON이 끝나는 줄까지만이다. 뒤의 글까지 빼지 않는다. JSON도 없으면 뺄 것이 없어 start의 앞이다(빈 범위).
    private fun findEnd(lines: List<String>, start: Int, mark: String): Int {
        val next: Int = (start + 1 until lines.size).find { FENCE_LINE.matches(lines[it]) } ?: lines.size
        if (next < lines.size && closes(lines[next], mark.take(3))) return next
        return (start until next).find { lines[it].trimEnd().endsWith('}') } ?: (start - 1)
    }

    private fun closes(line: String, mark: String): Boolean = line.trim().let { text -> text.length >= mark.length && text.all { it == mark.first() } }

    companion object {
        // 목록 안에 적은 것도 줄의 처음이다. 인용(>)은 agent의 답이 아니라 남의 글이라 넣지 않는다. 되짚지 않게 한다(+).
        private const val LINE_START = """(?:[\s*+\-]|\d{1,3}[.)]){0,20}+"""
        private val FENCE_LINE = Regex("""$LINE_START(`{3,}+|~{3,}+)(.*)""")
    }
}
