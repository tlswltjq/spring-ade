package com.ade.domain

import tools.jackson.core.JacksonException
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper

// agent가 마지막 응답에 남긴 질문. 실행기마다 다른 도구를 두지 않고 정한 모양의 글로 받아 Claude Code와 Codex가 똑같이 묻는다.
class AgentQuestion(
    val content: InquiryContent,
    // 질문을 뺀 나머지. 어디까지 했는지 다음 agent에 넘긴다.
    val notes: String,
) {
    companion object {
        const val FENCE = "ade-question"

        // agent에게 보여 줄 모양.
        val EXAMPLE: String = """
            ```$FENCE
            {"question": "무엇을 정해야 하는지 한 문장", "background": "무엇을 보았고 왜 스스로 정할 수 없는지", "options": ["고를 수 있는 것", "다른 것"], "recommended": 1, "reason": "추천하는 이유와, 다른 것을 고르면 달라지는 것"}
            ```
        """.trimIndent()

        private const val UNREADABLE = "agent가 물었지만 정해진 모양이 아니라 그대로 옮긴다. 아래의 글을 읽고 답한다."
        private val OPENING = Regex("""\s*(`{3,}|~{3,})\s*([^\s`]*)[^`]*""")

        // 묻지 않았으면 null이다. 모양이 틀렸다고 버리지 않는다. 버리면 정하지 않은 채로 PR이 열린다.
        fun read(response: String?, jsonMapper: JsonMapper): AgentQuestion? {
            val lines: List<String> = response?.lines() ?: return null
            val block: IntRange = findBlock(lines) ?: return null
            val text: String = lines.subList(block.first + 1, block.last).joinToString("\n").trim()
            val notes: String = (lines.take(block.first) + lines.drop(block.last + 1)).joinToString("\n").trim()
            val content: InquiryContent = parse(text, jsonMapper) ?: InquiryContent.of(UNREADABLE, background = text.ifEmpty { notes })
            return AgentQuestion(content, notes)
        }

        // 여는 줄과 닫는 줄. 여럿이면 마지막 것이다. 다른 code block 안에 예로 든 것은 질문이 아니다. 닫지 않았으면 끝까지다.
        private fun findBlock(lines: List<String>): IntRange? {
            var found: IntRange? = null
            var start = 0
            while (start < lines.size) {
                val opening: MatchResult? = OPENING.matchEntire(lines[start])
                if (opening == null) {
                    start++
                    continue
                }
                val fence: String = opening.groupValues[1]
                val closing = Regex("\\s*${Regex.escape(fence.take(1))}{${fence.length},}\\s*")
                // 앞의 code block을 닫지 않고 물었으면 질문이 그 안에 묻힌다. 예로 든 것이면 바깥을 더 길게 열었다.
                val forgotten = Regex("\\s*${Regex.escape(fence.take(1))}{${fence.length},}\\s*$FENCE\\s*")
                val end: Int = (start + 1 until lines.size).find { closing.matches(lines[it]) || forgotten.matches(lines[it]) } ?: lines.size
                if (opening.groupValues[2] == FENCE) found = start..end
                start = if (end < lines.size && forgotten.matches(lines[end])) end else end + 1
            }
            return found
        }

        private fun parse(text: String, jsonMapper: JsonMapper): InquiryContent? {
            val json: JsonNode = try {
                jsonMapper.readTree(text)
            } catch (_: JacksonException) {
                return null
            }
            if (!json.isObject) return null
            val options: JsonNode = json.path("options")
            // 고를 것을 버리고 물으면 사람이 다 있는 줄 안다.
            if (!options.isMissingNode && !options.isNull && !(options.isArray && options.size() <= InquiryContent.MAX_OPTIONS && options.values().all { it.isString && it.asString().isNotBlank() })) return null
            val question: String = textOf(json, "question")?.takeIf { it.isNotBlank() } ?: return null
            return InquiryContent.of(question, textOf(json, "background"), options.values().map { it.asString() }, json.path("recommended").takeIf { it.isInt }?.asInt(), textOf(json, "reason"))
        }

        private fun textOf(json: JsonNode, name: String): String? = json.path(name).takeIf { it.isString }?.asString()
    }
}

// agent가 일을 시작할 때 알아야 할, 사람에게 물은 것들.
class Consultation(
    // 이 작업이 물어 답을 받은 것. 물은 차례다.
    val answered: List<Inquiry> = emptyList(),
    // 바로 앞의 시도가 묻고 멈췄으면 그 응답에서 질문을 뺀 것.
    val notes: String? = null,
    // 더 물을 수 있는 수.
    val remaining: Int = 0,
)

// 설정 ade.worker에서 만든다(AdeConfiguration).
class InquiryPolicy(
    // 맡은 일 하나에서 사람에게 물을 수 있는 수. 사람이 다시 맡기면 새로 센다. 0이면 묻지 않는다.
    val maxQuestions: Int,
) {
    init {
        require(maxQuestions >= 0) { "ade.worker.max-questions는 0 이상이어야 합니다." }
    }
}
