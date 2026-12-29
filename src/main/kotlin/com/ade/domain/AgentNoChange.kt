package com.ade.domain

import tools.jackson.core.JacksonException
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper

// 바꿀 것이 없다고 본 agent가 마지막 응답에 남긴 까닭. AgentQuestion처럼 정한 모양의 글로 받아 어느 실행기든 똑같이 읽는다.
// agent의 말일 뿐이다. 정말 그런지는 서버가 확인한다(NoChangeExaminer).
class AgentNoChange(
    val claim: Claim,
    // 근거로 든 "경로:줄 설명". 정말 있는지는 아직 모른다.
    val evidence: List<String>,
    val reason: String?,
) {
    enum class Claim {
        // 이미 되어 있다.
        ALREADY_DONE,

        // 묻거나 조사하는 이슈라 글로 답했다.
        EXPLAINED,

        // 확실하지 않다.
        UNSURE,
    }

    companion object {
        const val FENCE = "ade-no-change"
        const val MAX_EVIDENCE = 10
        private const val MAX_EVIDENCE_LENGTH = 500

        // agent에게 보여 줄 모양.
        val EXAMPLE: String = """
            ```$FENCE
            {"result": "ALREADY_DONE", "evidence": ["src/auth/Login.kt:42 이미 구현되어 있는 내용"], "reason": "변경할 내용이 없는 이유"}
            ```
        """.trimIndent()

        // 목록 안에 적은 것도 줄의 처음이다. 인용(>)은 agent의 답이 아니라 남의 글이라 넣지 않는다. 되짚지 않게 한다(+).
        private const val LINE_START = """(?:[\s*+\-]|\d{1,3}[.)]){0,20}+"""
        private val FENCE_LINE = Regex("""$LINE_START(`{3,}+|~{3,}+)(.*)""")

        // 여는 줄. 이름을 조금 다르게 적어도 찾는다.
        private val OPENING = Regex("""$LINE_START(?:`{3,}+|~{3,}+)[ \t]{0,9}+(?:json[ \t]{1,9}+)?ade[-_ ]no[-_ ]changes?+(?![\w-])(.*)""", RegexOption.IGNORE_CASE)

        // 적지 않았거나 읽을 수 없으면 null이다. 여럿이면 마지막 것이다. 그것이 깨졌거나 앞의 것과 result가 다르면 어느 것이 답인지 짐작하지 않고 null이다.
        fun read(response: String?, jsonMapper: JsonMapper): AgentNoChange? {
            val lines: List<String> = response.orEmpty().lines()
            val blocks: List<AgentNoChange?> = findBlocks(lines).map { parse(textOf(lines, it), jsonMapper) }
            return blocks.lastOrNull()?.takeIf { last -> blocks.all { it == null || it.claim == last.claim } }
        }

        // 그 block을 뺀 나머지. 파일을 고쳤으면 쓸 데가 없고, 사람이 읽을 글에도 넣지 않는다.
        fun remove(response: String?): String? {
            val lines: List<String> = response?.lines() ?: return null
            val blocks: List<IntRange> = findBlocks(lines).filterNot { it.isEmpty() }.ifEmpty { return response }
            return lines.filterIndexed { index, _ -> blocks.none { index in it } }.joinToString("\n").replace(Regex("\n{3,}+"), "\n\n").trim()
        }

        // 여는 줄부터 닫는 줄까지. 한 줄에 다 적었으면 그 줄이다. 다른 code block 안에 있는 것은 예로 든 것이라 찾지 않는다.
        private fun findBlocks(lines: List<String>): List<IntRange> {
            val found: MutableList<IntRange> = mutableListOf()
            var index = 0
            while (index < lines.size) {
                val start: Int = index++
                val (mark: String, info: String) = FENCE_LINE.matchEntire(lines[start])?.destructured ?: continue
                if (OPENING.matches(lines[start])) {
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

        // 닫지 않았으면 JSON이 끝나는 줄까지만이다. 뒤의 글까지 빼지 않는다. JSON도 없으면 뺄 것이 없어 start의 앞이다(빈 범위).
        private fun findEnd(lines: List<String>, start: Int, mark: String): Int {
            val next: Int = (start + 1 until lines.size).find { FENCE_LINE.matches(lines[it]) } ?: lines.size
            if (next < lines.size && closes(lines[next], mark.take(3))) return next
            return (start until next).find { lines[it].trimEnd().endsWith('}') } ?: (start - 1)
        }

        private fun closes(line: String, mark: String): Boolean = line.trim().let { text -> text.length >= mark.length && text.all { it == mark.first() } }

        private fun textOf(lines: List<String>, block: IntRange): String {
            val first: String = checkNotNull(OPENING.matchEntire(lines[block.first])).groupValues[1]
            return (listOf(first) + lines.slice(block.first + 1..block.last)).joinToString("\n")
        }

        private fun parse(text: String, jsonMapper: JsonMapper): AgentNoChange? {
            val start: Int = text.indexOf('{')
            val end: Int = text.lastIndexOf('}')
            if (start < 0 || end < start) return null
            val json: JsonNode = try {
                jsonMapper.readTree(text.substring(start, end + 1))
            } catch (_: JacksonException) {
                return null
            }
            val claim: Claim = textOf(json.path("result"))?.let { value -> Claim.entries.find { it.name.equals(value.replace('-', '_').replace(' ', '_'), ignoreCase = true) } } ?: return null
            val evidence: JsonNode = json.path("evidence")
            // 하나만 적으며 배열로 감싸지 않아도 읽는다. 글이 아닌 것은 버린다.
            val items: List<JsonNode> = if (evidence.isArray) evidence.toList() else listOf(evidence)
            return AgentNoChange(claim, items.mapNotNull { textOf(it) }.map { cut(it.replace(Regex("""\s+"""), " "), MAX_EVIDENCE_LENGTH) }.distinct().take(MAX_EVIDENCE), textOf(json.path("reason"))?.let { cut(it, NoChange.MAX_REASON_LENGTH) })
        }

        // DB에 넣을 수 없는 글자(NUL, 짝이 없는 surrogate)는 쓸 수 없는 답으로 본다.
        private fun textOf(json: JsonNode): String? = json.takeIf { it.isString }?.asString()?.trim()?.takeIf { it.isNotEmpty() && '\u0000' !in it && isWellFormed(it) }

        // 글자 하나(surrogate pair)의 가운데를 자르지 않는다.
        private fun cut(text: String, limit: Int): String = text.take(limit).dropLastWhile { it.isHighSurrogate() }
    }
}
