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
            {"question": "담당자가 결정할 내용을 한 문장으로 적습니다", "background": "현재 상황과 직접 결정할 수 없는 이유를 적습니다", "options": ["첫 번째 선택지", "두 번째 선택지"], "recommended": 1, "reason": "추천하는 이유와 다른 선택지를 골랐을 때 달라지는 점을 적습니다"}
            ```
        """.trimIndent()

        private const val UNREADABLE = "에이전트의 질문이 정해진 형식과 달라 원문을 그대로 표시합니다. 아래 내용을 읽고 답변해 주세요."

        // 묻는 표시. 이름을 조금 다르게 적어도 찾는다. 되짚지 않게 한다(+). 없으면 `가 길게 이어진 응답에서 끝나지 않는다.
        private val TAG = Regex("""(?<![`~])(?:`{3,}+|~{3,}+)[ \t]{0,9}+(?:[a-z]{1,10}+[ \t]{1,9}+)?ade[-_ ]questions?+(?![\w-])""", RegexOption.IGNORE_CASE)
        private val FENCE_LINE = Regex("""((?:[\s*+\-]|\d{1,3}[.)]){0,20}+)(`{3,}+|~{3,}+)(.*)""")
        private val CLOSING_LINE = Regex("""(?m)^[ \t]{0,20}+(?:`{3,}+|~{3,}+)[ \t]*+$""")
        private val MARK = Regex("`{3,}+|~{3,}+")
        private val CLOSING = Regex("""\s{0,20}+(?:`{3,}+|~{3,}+)""")
        private val INLINE_MARK = Regex("`++")
        private val FENCE_ONLY = Regex("""[ \t]*+`{3}""")

        // 목록이나 강조 안에 적은 것도 줄의 처음이다.
        private val LINE_START = Regex("""[\s*+\-.)0-9]*+""")
        private val QUOTE_MARK = Regex("""(?m)^[ \t]{0,9}+>[ \t]?""")
        private const val MAX_TAGS = 20

        fun isIn(response: String?): Boolean = response != null && findTags(normalize(response)).isNotEmpty()

        // 묻지 않았으면 null이다. 내용의 모양이 틀렸다고 버리지 않는다. 버리면 정하지 않은 채로 PR이 열린다.
        fun read(response: String?, jsonMapper: JsonMapper): AgentQuestion? {
            val text: String = normalize(response ?: return null)
            val tags: List<IntRange> = findTags(text).ifEmpty { return null }
            // 여럿이면 읽을 수 있는 마지막 것이다.
            for (tag: IntRange in tags.takeLast(MAX_TAGS).asReversed()) {
                val json: IntRange = findJson(text, tag.last + 1) ?: continue
                val content: InquiryContent = parse(text.substring(json), jsonMapper) ?: continue
                val end: Int = CLOSING.matchAt(text, json.last + 1)?.range?.last ?: json.last
                return AgentQuestion(content, notesOf(text, tag.first, end + 1))
            }
            val tag: IntRange = tags.last()
            val lineEnd: Int = text.indexOf('\n', tag.last).let { if (it < 0) text.length else it }
            val close: IntRange = MARK.findAll(text.substring(0, lineEnd), tag.last + 1).lastOrNull()?.range ?: CLOSING_LINE.find(text, tag.last + 1)?.range ?: text.length..<text.length
            val raw: String = text.substring(tag.last + 1, close.first).trim()
            val notes: String = notesOf(text, tag.first, close.last + 1)
            return AgentQuestion(InquiryContent.of(UNREADABLE, background = raw.ifEmpty { notes }), notes)
        }

        // 인용(">") 안에 적었어도 읽을 수 있게 그 표시는 뺀다.
        private fun normalize(response: String): String = response.replace("\r\n", "\n").replace(QUOTE_MARK, "")

        private fun notesOf(text: String, start: Int, end: Int): String = (text.substring(0, start) + text.substring(end)).replace(Regex("\n{3,}+"), "\n\n").trim()

        // 묻는 표시들. 더 길거나 다른 표시로 감싼 code block 안의 것은 예로 든 것이라 뺀다. 그 block이 응답의 끝까지면 agent가 답을 감싼 것이라 빼지 않는다.
        private fun findTags(text: String): List<IntRange> {
            val end: Int = text.trimEnd().length
            val found: MutableList<IntRange> = mutableListOf()
            // 지금 들어 있는 code block의 여는 표시와, 그것을 열기 전까지 찾은 수.
            var opened: String? = null
            var isDiff = false
            var foundBefore = 0
            var start = 0
            while (start < end) {
                val lineEnd: Int = text.indexOf('\n', start).let { if (it < 0) text.length else it }
                val line: String = text.substring(start, lineEnd)
                val fence: MatchResult? = FENCE_LINE.matchEntire(line)
                val mark: String? = fence?.groupValues?.get(2)
                val rest: String = fence?.groupValues?.get(3).orEmpty()
                val current: String? = opened
                val couldClose: Boolean = mark != null && current != null && mark.first() == current.first() && mark.length >= current.length
                // diff에서 더하거나 뺀 줄은 고친 파일의 글이다.
                val isChangedLine: Boolean = current != null && isDiff && (line.startsWith("+") || line.startsWith("-"))
                val asking: List<IntRange> = if (isChangedLine) emptyList() else TAG.findAll(line).map { it.range }.toList().takeLast(MAX_TAGS).filter { asks(text, line, it, lineEnd) }
                when {
                    couldClose && rest.isBlank() && fence?.groupValues?.get(1).isNullOrBlank() -> {
                        if (lineEnd < end) while (found.size > foundBefore && wraps(current.orEmpty(), text, found.last())) found.removeLast()
                        opened = null
                    }
                    asking.isNotEmpty() -> {
                        asking.mapTo(found) { it.first + start..it.last + start }
                        // 앞의 code block을 닫지 않고 물은 것이다. 묻는 표시로 연 block을 닫을 때는 빼지 않는다.
                        if (mark != null && (current == null || couldClose)) {
                            opened = mark.takeIf { it.take(3) !in rest }
                            isDiff = false
                            foundBefore = found.size
                        }
                    }
                    mark != null && current == null && !(mark.startsWith("`") && "`" in rest) -> {
                        opened = mark
                        isDiff = rest.trim() == "diff"
                        foundBefore = found.size
                    }
                }
                start = lineEnd + 1
            }
            return found
        }

        // 여는 표시 mark가 그 묻는 표시를 감쌌는지. 같은 표시로는 감쌀 수 없다. 그러면 여닫는 짝을 잘못 맞춘 것이다.
        private fun wraps(mark: String, text: String, tag: IntRange): Boolean = mark.first() != text[tag.first] || MARK.matchAt(text, tag.first)!!.value.length < mark.length

        // 표시를 말하기만 한 것("```ade-question``` 블록은 쓰지 않았다")이면 아니다. 그것으로 멈추면 끝낸 일이 PR이 되지 못한다.
        private fun asks(text: String, line: String, tag: IntRange, lineEnd: Int): Boolean {
            val rest: String = line.substring(tag.last + 1).trim(' ', '\t', '*')
            val before: String = line.substring(0, tag.first).trimEnd()
            // 표시를 다시 `로 감싼 것은 말하는 것이다. 앞의 `가 짝이 맞거나 앞의 block을 닫은 것이면 감싼 것이 아니다.
            if (before.endsWith("`") && INLINE_MARK.findAll(before).count() % 2 == 1 && !FENCE_ONLY.matches(before)) return false
            val isAtStart: Boolean = LINE_START.matches(before)
            if (rest.startsWith("{") || (rest.isEmpty() && isAtStart)) return true
            if ("`" in rest) return false
            if (text.substring(lineEnd, minOf(lineEnd + 100, text.length)).trimStart().startsWith("{")) return true
            val body: String = textToClosing(text, lineEnd) ?: return false
            // 여는 줄에 글로 물었으면 그 문단에서 닫아야 한다. 뒤에 나온 것은 다른 block일 수 있다.
            return rest.isEmpty() || (isAtStart && (body.isBlank() || "\n\n" !in body))
        }

        // from부터 닫는 줄까지의 글. 그 앞에서 다른 block을 열었으면 null이다.
        private fun textToClosing(text: String, from: Int): String? {
            val mark: Int = MARK.find(text, from)?.range?.first ?: return null
            val lineStart: Int = text.lastIndexOf('\n', mark) + 1
            return if (lineStart > from && CLOSING_LINE.matchesAt(text, lineStart)) text.substring(from, lineStart) else null
        }

        // 표시 뒤에 처음 나오는 JSON object. 글 안에 든 괄호와 code block의 표시에 걸리지 않게 문자열을 가려 센다. 끝나지 않았으면 null이다.
        private fun findJson(text: String, from: Int): IntRange? {
            val start: Int = text.indexOf('{', from).takeIf { it >= 0 && CLOSING_LINE.find(text, from)?.let { close -> close.range.first < it } != true } ?: return null
            var depth = 0
            var inString = false
            var index: Int = start
            while (index < text.length) {
                when (text[index]) {
                    '\\' -> if (inString) index++
                    '"' -> inString = !inString
                    '{' -> if (!inString) depth++
                    '}' -> if (!inString && --depth == 0) return start..index
                }
                index++
            }
            return null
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
