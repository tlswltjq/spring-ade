package com.ade.domain

import tools.jackson.core.JacksonException
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper

// agent가 맡은 일을 하다가 발견해 응답에 적은, 그 일과 관계없는 문제 하나. AgentNoChange처럼 정한 모양의 글로 받아 어느 실행기든 똑같이 읽는다.
class AgentFinding(
    val title: String,
    val body: String,
    // 근거로 든 "경로:줄 설명". 하나 이상 있다. 정말 있는지는 확인하지 않는다. 고칠 문제인지는 등록한 뒤에 분류하며 본다.
    val evidence: List<String>,
) {
    companion object {
        const val FENCE = "ade-finding"

        private const val EXAMPLE_TITLE = "무엇이 문제인지 한 문장"

        // agent에게 보여 줄 모양.
        val EXAMPLE: String = """
            ```$FENCE
            {"title": "$EXAMPLE_TITLE", "body": "어떤 상황에서 무엇이 잘못되는지와 어떻게 되어야 하는지", "evidence": ["src/auth/Login.kt:42 여기에서 본 것"]}
            ```
        """.trimIndent()

        private val BLOCKS = AgentBlocks("ade[-_ ]findings?+")

        // 읽을 수 있는 block마다 그 줄과 문제들. 깨진 block은 넣지 않는다. 그대로 두어 사람이 응답에서 볼 수 있게 한다.
        fun find(lines: List<String>, jsonMapper: JsonMapper): Map<IntRange, List<AgentFinding>> =
            BLOCKS.find(lines).mapNotNull { block -> parse(BLOCKS.textOf(lines, block), jsonMapper)?.let { block to it } }.toMap()

        // 하나를 적은 object나, 여럿을 적은 배열이다. 하나라도 빠진 것이 있으면 null이다.
        private fun parse(text: String, jsonMapper: JsonMapper): List<AgentFinding>? {
            val start: Int = text.indexOfFirst { it == '{' || it == '[' }
            if (start < 0) return null
            val end: Int = text.lastIndexOf(if (text[start] == '{') '}' else ']')
            if (end < start) return null
            val json: JsonNode = try {
                jsonMapper.readTree(text.substring(start, end + 1))
            } catch (_: JacksonException) {
                return null
            }
            val items: List<AgentFinding?> = (if (json.isArray) json.toList() else listOf(json)).map { read(it) }
            return items.filterNotNull().takeIf { it.isNotEmpty() && it.size == items.size }
        }

        private fun read(json: JsonNode): AgentFinding? {
            // 보여 준 모양을 그대로 옮겨 적은 것은 문제가 아니다.
            val title: String = textOf(json.path("title"))?.takeIf { it != EXAMPLE_TITLE } ?: return null
            val body: String = textOf(json.path("body")) ?: return null
            val evidence: JsonNode = json.path("evidence")
            val items: List<String> = (if (evidence.isArray) evidence.toList() else listOf(evidence)).mapNotNull { textOf(it) }
            return if (items.isEmpty()) null else AgentFinding(title, body, items)
        }

        // DB에 넣을 수 없는 글자(NUL, 짝이 없는 surrogate)는 쓸 수 없는 답으로 본다.
        private fun textOf(json: JsonNode): String? = json.takeIf { it.isString }?.asString()?.trim()?.takeIf { it.isNotEmpty() && '\u0000' !in it && isWellFormed(it) }
    }
}
