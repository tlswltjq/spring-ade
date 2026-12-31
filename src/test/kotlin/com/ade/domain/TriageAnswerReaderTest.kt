package com.ade.domain

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import tools.jackson.databind.json.JsonMapper

class TriageAnswerReaderTest {
    private val reader = TriageAnswerReader(JsonMapper.builder().build())

    @Test
    @DisplayName("앞뒤에 다른 글이 있어도 마지막 JSON을 읽는다")
    fun reads() {
        val result: TriageResult = reader.read("이슈를 읽었습니다.\n```json\n${answer(decision = "DUPLICATE", duplicateOf = "12")}\n```", setOf(12))

        assertEquals(listOf(IssueLabel.BUG, MergeGrade.T1, TriageDecision.DUPLICATE, "저장하면 오류가 납니다.", 12), with(result) { listOf(kind, grade, decision, reason, duplicateOf) })
    }

    @Test
    @DisplayName("중복이 아니면 이슈 번호를 적어도 무시한다")
    fun ignoresNumberUnlessDuplicate() {
        assertEquals(null, reader.read(answer(duplicateOf = "12"), setOf(12)).duplicateOf)
    }

    @ParameterizedTest
    @ValueSource(
        strings = [
            "작업이 필요합니다.",
            """{"kind": "ADE", "grade": "T1", "decision": "WORK", "reason": "이유"}""",
            """{"kind": "bug", "grade": "T1", "decision": "WORK", "reason": "이유"}""",
            """{"kind": "BUG", "grade": "T5", "decision": "WORK", "reason": "이유"}""",
            """{"kind": "BUG", "grade": "T1", "decision": "MERGE", "reason": "이유"}""",
            """{"kind": "BUG", "grade": "T1", "decision": "WORK", "reason": " @ "}""",
            """{"kind": "BUG", "grade": "T1", "decision": "WORK"}""",
            """{"kind": "BUG", "grade": "T1", "decision": "DUPLICATE", "reason": "이유"}""",
            """{"kind": "BUG", "grade": "T1", "decision": "DUPLICATE", "duplicateOf": 99, "reason": "이유"}""",
        ],
    )
    @DisplayName("정해 둔 값이 아니거나 목록에 없는 이슈를 중복이라고 하면 거절한다")
    fun rejects(response: String) {
        assertThrows(MalformedTriageException::class.java) { reader.read(response, setOf(12)) }
    }

    @Test
    @DisplayName("완료 조건을 물었으면 있는지와 초안을 읽는다. 초안에서도 멘션과 목록 표시를 빼고 다섯 개까지만 쓴다. 답하지 않으면 없는 것으로 본다")
    fun readsCriteria() {
        fun read(grade: String, more: String, decision: String = "WORK"): TriageResult = reader.read("""{"kind": "BUG", "grade": "$grade", "decision": "$decision", "reason": "이유"$more}""", emptySet(), hasIntent = true)

        assertFalse(read("T2", """, "hasCriteria": true""").lacksCriteria)
        val lacking: TriageResult = read("T2", """, "hasCriteria": false, "criteria": ["- [ ] @octo 버튼이\n# 있다.", "1. 지운다.", 3, "", "c", "d", "e", "f"]""")
        assertTrue(lacking.lacksCriteria)
        assertEquals(listOf("octo 버튼이 # 있다.", "지운다.", "c", "d", "e"), lacking.criteria)
        // 답하지 않았거나 읽을 수 없으면 없는 것으로 본다.
        listOf("", """, "hasCriteria": "true"""", """, "hasCriteria": false""", """, "hasCriteria": false, "criteria": [" "]""").forEach { more -> assertEquals(true to emptyList<String>(), read("T2", more).let { it.lacksCriteria to it.criteria }, more) }
        // 묻지 않았으면 읽지 않는다. 서버가 정하는 결론은 모델이 고를 수 없다.
        assertFalse(reader.read("""{"kind": "BUG", "grade": "T2", "decision": "WORK", "reason": "이유", "hasCriteria": false}""", emptySet()).lacksCriteria)
        assertThrows(MalformedTriageException::class.java) { read("T2", """, "hasCriteria": false, "criteria": ["a"]""", decision = "NEEDS_CRITERIA") }
        assertEquals(listOf("INTENT.md와 어긋나지 않는 방향을 ADE가 골라 진행합니다."), read("T2", "", decision = "NEEDS_DECISION").options)
        assertEquals(listOf("만들지 않습니다."), read("T2", """, "options": ["만들지 않습니다."]""", decision = "NEEDS_DECISION").options)
    }

    @Test
    @DisplayName("이유에서 멘션, 링크, 이미지, HTML, 보이지 않는 글자를 빼고 한 문단으로 만든다")
    fun cleansReason() {
        val result: TriageResult = reader.read(
            answer(reason = """@octo ![그림](https://evil.example/a.png) <img src=x onerror=alert(1)> **굵게**\n\n# 제목 [여기](http://evil.example)\u200b www.evil.example 확인 <!-- 숨은 글 --> `save_all()`"""),
            emptySet(),
        )

        assertFalse(listOf("@", "http", "evil", "<", "\n", "\u200B", "숨은 글", "[").any { it in result.reason }, result.reason)
        assertEquals(true, "`save_all()`" in result.reason, result.reason)
    }

    @ParameterizedTest
    @ValueSource(
        strings = [
            "&#64;octocat", "&commat;octocat", "&#x40;org/team", "&#@64;octocat", "＠octocat",
            "https:@//evil.example/x", "ww@w.evil.example/x", "_https://evil.example/x", "1https://evil.example/x", "ht@tps://evil.example/x", "htt\\u200bps://evil.example/x", "mail@to:a",
            "torvalds/linux#1", "C#12", "\\ud83d",
        ],
    )
    @DisplayName("글자를 끼우거나 바꿔 적은 멘션과 링크도 뺀다. 다른 저장소의 이슈로도, 이 저장소의 엉뚱한 이슈로도 이어지지 않게 한다")
    fun cleansDisguised(text: String) {
        val reason: String = reader.read(answer(reason = "확인 $text 부탁"), emptySet()).reason

        assertFalse(Regex("[@＠]|&#?\\w+;|://|www\\.|mailto:|#\\d|\\p{Cs}").containsMatchIn(reason), reason)
        assertTrue(reason.startsWith("확인 ") && reason.endsWith(" 부탁"), reason)
    }

    @Test
    @DisplayName("이 저장소의 이슈 번호와 보통의 &는 그대로 둔다")
    fun keepsPlainText() {
        val reason = "#12의 뒤에 R&D 화면에서 a && b를 확인합니다."
        assertEquals(reason, reader.read(answer(reason = reason), emptySet()).reason)
    }

    @Test
    @DisplayName("긴 이유는 자른다. 이모지의 가운데를 자르지 않는다")
    fun shortens() {
        assertEquals(TriageAnswerReader.MAX_REASON_LENGTH + 1, reader.read(answer(reason = "가".repeat(3000)), emptySet()).reason.length)
        assertEquals("가".repeat(499) + "…", reader.read(answer(reason = "가".repeat(499) + "😀".repeat(20)), emptySet()).reason)
    }

    @Test
    @DisplayName("사람이 정해야 하면 선택지를 읽는다. 번호와 목록 표시, 링크와 멘션을 빼고, 읽을 수 없는 것과 같은 것도 빼고 정해 둔 수까지만 쓴다")
    fun readsOptions() {
        fun read(options: String, decision: String = "NEEDS_DECISION"): List<String> = reader.read(answer(decision = decision).dropLast(1) + """, "options": $options}""", emptySet()).options

        val messy = """["1. 버튼을 추가합니다.", "- ## 화면을 나눕니다.", 3, null, " ", "버튼을 추가합니다.", "@octocat https://evil.example 확인", "```save()``` 사용"]"""
        assertEquals(listOf("버튼을 추가합니다.", "화면을 나눕니다.", "octocat (링크 생략) 확인", "`save()` 사용"), read(messy, "NEEDS_INFO"))
        assertEquals(listOf("3개로 나눕니다."), read("""["3개로 나눕니다."]"""))
        assertEquals(InquiryContent.MAX_OPTIONS, read((1..20).joinToString(",", "[", "]") { "\"선택지 $it\"" }).size)
        assertEquals(TriageAnswerReader.MAX_LINE_LENGTH + 1, read("""["${"가".repeat(500)}"]""").single().length)
        // 선택지가 없거나 모양이 달라도 분류는 받는다.
        assertEquals(listOf(emptyList<String>(), emptyList(), emptyList()), listOf("null", "\"하나\"", "{}").map { read(it) })
        assertEquals(emptyList<String>(), read("""["하나"]""", "WORK"))
    }

    private fun answer(decision: String = "WORK", duplicateOf: String = "null", reason: String = "저장하면 오류가 납니다."): String =
        """{"kind": "BUG", "grade": "T1", "decision": "$decision", "duplicateOf": $duplicateOf, "reason": "$reason"}"""
}
