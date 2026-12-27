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

        // 묻는 표시. 줄의 어디에 있든, 이름을 조금 다르게 적었든 찾는다. 찾지 못하면 정하지 않은 채로 PR이 열린다.
        private val TAG = Regex("""(`{3,}|~{3,})[ \t]*(?:json[ \t]+)?ade[-_]question(?![\w-])[ \t*`]{0,9}""", RegexOption.IGNORE_CASE)
        private val FENCE_LINE = Regex("""\s{0,20}(`{3,}|~{3,})(.*)""")
        private val QUOTE_MARK = Regex("""(?m)^[ \t]{0,9}>[ \t]?""")

        fun isIn(response: String?): Boolean = response != null && findTag(response) != null

        // 묻지 않았으면 null이다. 모양이 틀렸다고 버리지 않는다. 버리면 정하지 않은 채로 PR이 열린다.
        fun read(response: String?, jsonMapper: JsonMapper): AgentQuestion? {
            val tag: MatchResult = response?.let { findTag(it) } ?: return null
            val start: Int = tag.groups[1]!!.range.first
            // 한 줄에 다 적었으면 이름 바로 뒤의 `는 닫는 표시다.
            val body: Int = tag.range.last + 1
            val close: IntRange = findClose(response, body, tag.groupValues[1])
            val text: String = response.substring(body, close.first).let { if (isQuoted(response, start)) it.replace(QUOTE_MARK, "") else it }.trim()
            val notes: String = (response.substring(0, start) + response.substring(close.last + 1)).replace(Regex("\\n{3,}"), "\n\n").trim()
            return AgentQuestion(parse(text, jsonMapper) ?: InquiryContent.of(UNREADABLE, background = text.ifEmpty { notes }), notes)
        }

        // 여럿이면 마지막 것이다. 더 길거나 다른 표시로 감싸 닫은 code block 안의 것은 예로 든 것이다. 응답 전체를 감쌌으면 예가 아니다.
        private fun findTag(response: String): MatchResult? {
            val examples: List<IntRange> = findExamples(response)
            return TAG.findAll(response).lastOrNull { found -> examples.none { found.range.first in it } }
        }

        private fun findExamples(response: String): List<IntRange> {
            val examples: MutableList<IntRange> = mutableListOf()
            var opened: Pair<Int, String>? = null
            var offset = 0
            for (line: String in response.split("\n")) {
                val fence: MatchResult? = FENCE_LINE.matchEntire(line.trimEnd('\r'))
                if (fence != null) {
                    val mark: String = fence.groupValues[1]
                    val current: Pair<Int, String>? = opened
                    if (current == null) {
                        opened = offset to mark
                    } else if (mark.first() == current.second.first() && mark.length >= current.second.length) {
                        when {
                            // 닫지 않은 code block 뒤에 물은 것이다.
                            TAG.containsMatchIn(line) -> opened = offset to mark
                            fence.groupValues[2].isBlank() -> {
                                val range: IntRange = current.first..<offset + line.length
                                // 묻는 표시로 연 것은 질문이다.
                                if (!TAG.matchesAt(response, current.first + response.substring(current.first).indexOf(current.second)) && response.trim().length > response.substring(range).trim().length) examples += range
                                opened = null
                            }
                        }
                    }
                }
                offset += line.length + 1
            }
            return examples
        }

        // 닫는 표시. 이름을 적은 줄에서 닫았으면 그것이고, 아니면 표시만 있는 줄이다. JSON 안에 든 표시를 닫는 것으로 보지 않는다. 닫지 않았으면 끝까지다.
        private fun findClose(response: String, body: Int, fence: String): IntRange {
            val mark: String = Regex.escape(fence.take(1)) + "{${fence.length},}"
            val lineEnd: Int = response.indexOf('\n', body).let { if (it < 0) response.length else it }
            Regex("$mark[ \\t]*").findAll(response.substring(body, lineEnd)).lastOrNull()?.let { return it.range.first + body..it.range.last + body }
            return Regex("(?m)^[ \\t>]{0,20}$mark[ \\t]*\\r?$").find(response, body)?.range ?: response.length..<response.length
        }

        private fun isQuoted(response: String, start: Int): Boolean = response.substring(response.lastIndexOf('\n', start) + 1, start).trimStart().startsWith(">")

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
    // 지금 맡은 일을 하며 물어 답을 받은 것. 물은 차례다.
    val answered: List<Inquiry> = emptyList(),
    // 그전에 답을 받은 것. PR을 고치는 일이면 그 PR을 만들며 정한 것이다. 이번에 시킨 것이 더 나중의 말이다.
    val answeredBefore: List<Inquiry> = emptyList(),
    // 바로 앞의 시도가 묻고 멈췄으면 그 응답에서 질문을 뺀 것.
    val notes: String? = null,
    // 그 질문에 답을 듣지 못했으면 그 질문. 물을 수 있는 횟수를 다 썼거나, 답하지 않고 취소했다가 다시 맡긴 것이다.
    val unanswered: InquiryContent? = null,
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
