package com.ade.domain

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import tools.jackson.databind.json.JsonMapper

class AgentQuestionTest {
    private val json = """{"question": "지난 토큰을 어떻게 할까?", "background": "형식이 바뀐다", "options": ["버린다", "둔다"], "recommended": 2, "reason": "끊기지 않는다"}"""

    @Test
    @DisplayName("정한 모양의 질문을 읽고 나머지는 이어받을 agent에게 넘길 글로 둔다")
    fun reads() {
        val asked: AgentQuestion = read("로그인까지 고쳤다.\n\n${block(json)}\n남은 것은 만료다.")
        assertEquals("지난 토큰을 어떻게 할까?|형식이 바뀐다|[버린다, 둔다]|2|끊기지 않는다", describe(asked.content))
        assertEquals("로그인까지 고쳤다.\n\n남은 것은 만료다.", asked.notes)

        assertEquals("[]", read(block("""{"question": "값이 무엇인가?"}""")).content.options.toString())
        // agent에게 보여 주는 예도 읽혀야 한다.
        assertEquals(2, read(AgentQuestion.EXAMPLE).content.options.size)
    }

    @Test
    @DisplayName("묻지 않았거나 다른 code block 안에 예로 든 것은 질문이 아니다")
    fun ignores() {
        listOf(null, "", "고쳤다", "```kotlin\nval a = 1\n```", "`ade-question`을 읽는 코드를 고쳤다", "````markdown\n${block(json)}\n````\n끝", "```\nade-question\n```").forEach {
            assertNull(AgentQuestion.read(it, JsonMapper()), it)
        }
    }

    @Test
    @DisplayName("조금 다르게 적어도 질문으로 읽는다. 여럿이면 마지막 것이다")
    fun tolerates() {
        listOf(
            "```ade-question\n$json", "    ```ade-question\r\n$json\r\n    ```", "~~~ade-question\n$json\n~~~", "``` ade-question\n$json\n```",
            "```kotlin\n닫지 않았다\n${block(json)}", "${block("""{"question": "앞의 질문"}""")}\n${block(json)}", "```kotlin\nval a = 1\n```\n${block(json)}\n```\n로그\n```",
        ).forEach { assertEquals("지난 토큰을 어떻게 할까?", read(it).content.question, it) }
    }

    // 읽지 못하고 지나치면 정하지 않은 채로 PR이 열린다.
    @Test
    @DisplayName("한 줄에 적거나 목록, 인용 안에 적거나 이름이나 여닫는 표시가 조금 달라도 묻는 것으로 읽는다")
    fun toleratesSloppyFences() {
        listOf(
            "고쳤다\n```ade-question $json```", "고쳤다\n```ade-question $json ```", "고쳤다\n- ```ade-question\n  $json\n  ```", "1. ```ade-question\n   $json\n   ```",
            "고쳤다\n> ```ade-question\n> $json\n> ```", "```ADE-QUESTION\n$json\n```", "```ade_question\n$json\n```", "```json ade-question\n$json\n```", "질문이다: ```ade-question\n$json\n```",
            "**```ade-question**\n$json\n```", "~~~\n로그\n```ade-question\n$json\n```", "````text\n로그\n```\n\n${block(json)}", "````markdown\n고쳤다\n${block(json)}\n````",
            "```ade-question $json\n```", "```ade-question\n${json.dropLast(1)}, \"etc\": \"```kotlin\\n```\"}\n```",
        ).forEach { assertEquals("지난 토큰을 어떻게 할까?", read(it).content.question, it) }
        assertEquals("고쳤다\n\n남았다", read("고쳤다\n```ade-question $json```\n남았다").notes)
        assertNull(AgentQuestion.read("고쳤다\n~~~\n${block(json)}\n~~~\n끝", JsonMapper()))
        assertTrue(AgentQuestion.isIn(block(json)) && !AgentQuestion.isIn("고쳤다") && !AgentQuestion.isIn(null))
    }

    @Test
    @DisplayName("읽을 수 없는 모양이어도 버리지 않고 적은 그대로 사람에게 묻는다")
    fun keepsUnreadable() {
        val broken: List<String> = listOf(
            "지난 토큰을 어떻게 할까?", """{"question": "어떻게 할까?",""", """{"question": " "}""", """{"question": 3}""", """["어떻게 할까?"]""",
            """{"question": "어떻게 할까?", "options": ["1", "2", "3", "4", "5"]}""", """{"question": "어떻게 할까?", "options": ["하나", ""]}""", """{"question": "어떻게 할까?", "options": "하나"}""",
        )
        broken.forEach { text ->
            val content: InquiryContent = read(block(text)).content
            assertTrue("정해진 모양이 아니라" in content.question, content.question)
            assertEquals("$text []", "${content.background} ${content.options}")
        }
        assertEquals("여기까지 했다", read("여기까지 했다\n${block("")}").content.background)
        assertNull(read(block("")).content.background)
    }

    @Test
    @DisplayName("추천한 번호가 엉뚱해도 질문은 읽는다")
    fun dropsOddRecommendation() {
        listOf("0", "3", "\"2\"", "1.5", "null").forEach {
            assertNull(read(block("""{"question": "어떻게 할까?", "options": ["하나", "둘"], "recommended": $it}""")).content.recommended, it)
        }
    }

    private fun read(response: String): AgentQuestion = checkNotNull(AgentQuestion.read(response, JsonMapper())) { "질문으로 읽지 않았다: $response" }

    private fun block(json: String): String = "```ade-question\n$json\n```"

    private fun describe(content: InquiryContent): String = with(content) { "$question|$background|$options|$recommended|$reason" }
}
