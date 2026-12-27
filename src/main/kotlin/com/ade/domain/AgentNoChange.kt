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
            {"result": "ALREADY_DONE", "evidence": ["src/auth/Login.kt:42 무엇이 되어 있는지"], "reason": "왜 바꿀 것이 없는지"}
            ```
        """.trimIndent()

        // 여는 줄. 이름을 조금 다르게 적거나 목록, 인용 안에 적어도 찾는다. 되짚지 않게 한다(+).
        private val OPENING = Regex("""[\s>*+\-]{0,20}+(`{3,}+|~{3,}+)[ \t]{0,9}+(?:json[ \t]{1,9}+)?ade[-_ ]no[-_ ]changes?+(?![\w-])(.*)""", RegexOption.IGNORE_CASE)
        private val CLOSING = Regex("""[\s>]{0,20}+(?:`{3,}+|~{3,}+)\s*+""")
        private val QUOTE_MARK = Regex("""^[ \t]{0,9}+>[ \t]?""")

        // 적지 않았거나 읽을 수 없으면 null이다. 여럿이면 읽을 수 있는 마지막 것이다.
        fun read(response: String?, jsonMapper: JsonMapper): AgentNoChange? {
            val lines: List<String> = response.orEmpty().lines()
            return findBlocks(lines).asReversed().firstNotNullOfOrNull { parse(textOf(lines, it), jsonMapper) }
        }

        // 그 block을 뺀 나머지. 파일을 고쳤으면 쓸 데가 없고, 사람이 읽을 글에도 넣지 않는다.
        fun remove(response: String?): String? {
            val lines: List<String> = response?.lines() ?: return null
            val blocks: List<IntRange> = findBlocks(lines).ifEmpty { return response }
            return lines.filterIndexed { index, _ -> blocks.none { index in it } }.joinToString("\n").replace(Regex("\n{3,}+"), "\n\n").trim()
        }

        // 여는 줄부터 닫는 줄까지. 한 줄에 다 적었으면 그 줄이고, 닫지 않았으면 끝까지다. 다른 code block 안에 예로 든 것은 빼지 않는다. 읽히지 않으면 확인하지 못한 것이 된다.
        private fun findBlocks(lines: List<String>): List<IntRange> {
            val found: MutableList<IntRange> = mutableListOf()
            var index = 0
            while (index < lines.size) {
                val opening: MatchResult? = OPENING.matchEntire(lines[index])
                if (opening != null) {
                    val start: Int = index
                    if (opening.groupValues[1].take(3) !in opening.groupValues[2]) {
                        while (index + 1 < lines.size && !CLOSING.matches(lines[index + 1])) index++
                        if (index + 1 < lines.size) index++
                    }
                    found += start..index
                }
                index++
            }
            return found
        }

        private fun textOf(lines: List<String>, block: IntRange): String {
            val first: String = checkNotNull(OPENING.matchEntire(lines[block.first])).groupValues[2]
            return (listOf(first) + lines.slice(block.first + 1..block.last)).joinToString("\n") { it.replace(QUOTE_MARK, "") }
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
