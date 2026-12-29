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
    // known은 모델에 보여 준 다른 이슈의 번호다.
    fun read(response: String?, known: Set<Int>): TriageResult {
        val json: JsonNode = jsonMapper.findLastObject(response.orEmpty()) ?: reject("응답에 JSON 객체가 없습니다.")
        val kind: IssueLabel = IssueLabel.KINDS.find { it.name == text(json, "kind") } ?: reject("kind의 값이 올바르지 않습니다.")
        val grade: MergeGrade = MergeGrade.entries.find { it.name == text(json, "grade") } ?: reject("grade의 값이 올바르지 않습니다.")
        val decision: TriageDecision = TriageDecision.entries.find { it.name == text(json, "decision") } ?: reject("decision의 값이 올바르지 않습니다.")
        val reason: String = clean(text(json, "reason").orEmpty())
        if (reason.isEmpty()) reject("reason이 비어 있습니다.")
        val duplicateOf: Int? = if (decision == TriageDecision.DUPLICATE) json.get("duplicateOf")?.takeIf { it.isInt }?.intValue() ?: reject("중복된 이슈의 번호가 없습니다.") else null
        if (duplicateOf != null && duplicateOf !in known) reject("목록에 없는 이슈를 중복이라고 했습니다.")
        return TriageResult(kind, grade, decision, reason, duplicateOf)
    }

    private fun text(json: JsonNode, name: String): String? = json.get(name)?.takeIf { it.isString }?.stringValue()

    // 이슈는 누구나 쓸 수 있고 모델은 그 글을 옮길 수 있다. 공개 댓글로 다른 사람을 부르거나, 링크와 이미지를 보여 주거나, 다른 글처럼 보이지 않게 한다.
    private fun clean(reason: String): String = reason.visibleText()
        .replace(CONTROLS, " ")
        .replace(LINK, "(링크 생략)")
        .replace(MARKUP, " ")
        .replace("@", "")
        .replace(SPACES, " ")
        .trim()
        .let { if (it.length <= MAX_REASON_LENGTH) it else it.take(MAX_REASON_LENGTH).trimEnd() + "…" }

    private fun reject(reason: String): Nothing = throw MalformedTriageException(reason)

    companion object {
        const val MAX_REASON_LENGTH = 500

        private val CONTROLS = Regex("[\\p{Cc}\\p{Cf}\\p{Co}]")
        private val LINK = Regex("""(?i)\b(?:[a-z][a-z0-9+.-]*://|www\.|mailto:)\S*""")

        // Markdown과 HTML의 표시. 이유는 글로만 보여 준다. 밑줄과 `는 코드의 이름에 쓰여 남긴다.
        private val MARKUP = Regex("""[\[\]<>*|~\\]|^(?:(?:#{1,6}|[>+-])\s+)+""")
        private val SPACES = Regex("\\s+")
    }
}

// 모델의 답이 정해 둔 모양과 다르다. 다시 물으면 될 수 있다.
class MalformedTriageException(val reason: String) : RuntimeException(reason)
