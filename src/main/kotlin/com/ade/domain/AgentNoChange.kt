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

        private val BLOCKS = AgentBlocks("ade[-_ ]no[-_ ]changes?+")

        // 적지 않았거나 읽을 수 없으면 null이다. 여럿이면 마지막 것이다. 그것이 깨졌거나 앞의 것과 result가 다르면 어느 것이 답인지 짐작하지 않고 null이다.
        fun read(response: String?, jsonMapper: JsonMapper): AgentNoChange? {
            val lines: List<String> = response.orEmpty().lines()
            val blocks: List<AgentNoChange?> = BLOCKS.find(lines).map { parse(BLOCKS.textOf(lines, it), jsonMapper) }
            return blocks.lastOrNull()?.takeIf { last -> blocks.all { it == null || it.claim == last.claim } }
        }

        // 그 block을 뺀 나머지. 파일을 고쳤으면 쓸 데가 없고, 사람이 읽을 글에도 넣지 않는다.
        fun remove(response: String?): String? {
            val lines: List<String> = response?.lines() ?: return null
            val blocks: List<IntRange> = BLOCKS.find(lines).filterNot { it.isEmpty() }.ifEmpty { return response }
            return lines.filterIndexed { index, _ -> blocks.none { index in it } }.joinToString("\n").replace(Regex("\n{3,}+"), "\n\n").trim()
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
