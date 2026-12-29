package com.ade.domain

import com.ade.ConditionalOnAppMode
import org.springframework.stereotype.Component
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper

// 모델이 분류한 답을 읽는다. 정해 둔 값이 아니면 MalformedTriageException이다. 짐작해서 고쳐 읽지 않는다.
@Component
@ConditionalOnAppMode
class TriageAnswerReader(
    private val jsonMapper: JsonMapper,
) {
    // known은 모델에 보여 준 다른 이슈의 번호다. hasIntent면 저장소의 INTENT.md도 보여 주고 완료 조건이 있는지 물었다.
    fun read(response: String?, known: Set<Int>, hasIntent: Boolean = false): TriageResult {
        val json: JsonNode = jsonMapper.findLastObject(response.orEmpty()) ?: reject("응답에 JSON 객체가 없습니다.")
        val kind: IssueLabel = IssueLabel.KINDS.find { it.name == text(json, "kind") } ?: reject("kind의 값이 올바르지 않습니다.")
        val grade: MergeGrade = MergeGrade.entries.find { it.name == text(json, "grade") } ?: reject("grade의 값이 올바르지 않습니다.")
        val decision: TriageDecision = TriageDecision.entries.find { it.name == text(json, "decision") && it != TriageDecision.NEEDS_CRITERIA } ?: reject("decision의 값이 올바르지 않습니다.")
        val reason: String = clean(text(json, "reason").orEmpty(), MAX_REASON_LENGTH)
        if (reason.isEmpty()) reject("reason이 비어 있습니다.")
        val duplicateOf: Int? = if (decision == TriageDecision.DUPLICATE) json.get("duplicateOf")?.takeIf { it.isInt }?.intValue() ?: reject("중복된 이슈의 번호가 없습니다.") else null
        if (duplicateOf != null && duplicateOf !in known) reject("목록에 없는 이슈를 중복이라고 했습니다.")
        val options: List<String> = if (decision.needsPerson) lines(json, "options", InquiryContent.MAX_OPTIONS) else emptyList()
        val result = TriageResult(kind, grade, decision, reason, duplicateOf, options)
        return if (hasIntent) compareWithIntent(json, result) else result
    }

    // 완료 조건이 있는지 알 수 없으면 없는 것으로 본다. 답을 버리고 다시 묻지는 않는다. 완료 조건이 없어도 되는 이슈까지 분류하지 못한다.
    private fun compareWithIntent(json: JsonNode, result: TriageResult): TriageResult = result.copy(
        // 추천이 없으면 서버가 "이슈의 내용에 맞는 방향"을 추천한다. INTENT.md와 어긋나서 물었을 때는 맞지 않는다.
        options = if (result.decision == TriageDecision.NEEDS_DECISION) result.options.ifEmpty { listOf(KEEP_INTENT) } else result.options,
        lacksCriteria = json.get("hasCriteria")?.takeIf { it.isBoolean }?.booleanValue() != true,
        criteria = lines(json, "criteria", MAX_CRITERIA),
    )

    // 읽을 수 없는 것은 빼고 나머지를 쓴다.
    private fun lines(json: JsonNode, name: String, limit: Int): List<String> = json.get(name)?.takeIf { it.isArray }?.toList().orEmpty()
        .filter { it.isString }.map { clean(it.stringValue(), MAX_LINE_LENGTH).replace(LIST_MARKS, "").replace(BACKTICKS, "`") }.filter { it.isNotEmpty() }.distinct().take(limit)

    private fun text(json: JsonNode, name: String): String? = json.get(name)?.takeIf { it.isString }?.stringValue()

    // 이슈는 누구나 쓸 수 있고 모델은 그 글을 옮길 수 있다. 공개 댓글로 다른 사람을 부르거나, 링크와 이미지를 보여 주거나, 다른 글처럼 보이지 않게 한다.
    // 글자를 없애기만 하는 것을 먼저 하고, 그 뒤로는 빈칸으로 바꾼다. 뒤에서 글자를 없애면 앞뒤가 이어져 새 링크가 생길 수 있다.
    private fun clean(text: String, limit: Int): String = text.take(limit * 4).visibleText()
        .replace(REMOVED, "")
        .replace(CONTROLS, " ")
        .replace(ENTITY, "& $1 ")
        .replace(LINK, "(링크 생략)")
        .replace(OTHER_REPOSITORY, "# ")
        .replace(MARKUP, " ")
        .replace(SPACES, " ")
        .trim()
        .let { if (it.length <= limit) it else it.take(limit).dropLastWhile { last -> last.isHighSurrogate() }.trimEnd() + "…" }

    private fun reject(reason: String): Nothing = throw MalformedTriageException(reason)

    companion object {
        const val MAX_REASON_LENGTH = 500
        // 선택지와 완료 조건 하나의 길이.
        const val MAX_LINE_LENGTH = 200
        const val MAX_CRITERIA = 5
        private const val KEEP_INTENT = "INTENT.md와 어긋나지 않는 방향을 ADE가 골라 진행합니다."

        // 선택지와 완료 조건은 목록으로 보여 준다. 모델이 붙인 번호와, 목록 안에서 제목이나 code block이 되는 표시를 뺀다.
        private val LIST_MARKS = Regex("^(?:(?:\\d{1,2}[.)]|[-+]|#{1,6})\\s+)+")
        private val BACKTICKS = Regex("`{2,}")

        // 멘션의 표시, 화면에 보이지 않아 글자 사이에 끼울 수 있는 글자, 반쪽만 남은 이모지.
        private val REMOVED = Regex("[@＠\\p{Cf}\\p{Co}\\p{Cs}]")
        private val CONTROLS = Regex("\\p{Cc}")

        // HTML entity. GitHub는 &#64;를 @로 보여 준다. &만 띄우면 이 저장소의 이슈 #64로 연결된다.
        private val ENTITY = Regex("&(#?)(?=\\w+;)")
        private val LINK = Regex("""(?i)[a-z0-9+.-]*://\S*|www\.\S*|mailto:\S*""")

        // 다른 저장소의 이슈를 적으면 GitHub가 그 이슈에도 알린다. 앞을 띄우면 이 저장소의 이슈로 연결되므로 뒤를 띄운다.
        private val OTHER_REPOSITORY = Regex("(?<=[\\w.-])#(?=\\d)")

        // Markdown과 HTML의 표시. 이유는 글로만 보여 준다. 밑줄과 `는 코드의 이름에 쓰여 남긴다.
        private val MARKUP = Regex("""[\[\]<>*|~\\]""")
        private val SPACES = Regex("\\s+")
    }
}

// 모델의 답이 정해 둔 모양과 다르다. 다시 물으면 될 수 있다.
class MalformedTriageException(val reason: String) : RuntimeException(reason)
