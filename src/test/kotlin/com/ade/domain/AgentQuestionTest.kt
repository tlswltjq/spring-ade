package com.ade.domain

import java.time.Duration
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTimeoutPreemptively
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

    // 멈추면 끝낸 일이 PR이 되지 못하고, 사람은 답할 것이 없는 질문을 받는다.
    @Test
    @DisplayName("표시를 말하기만 했거나 예로 들었으면 묻는 것이 아니다")
    fun ignoresMention() {
        listOf(
            "설명을 고쳤다. ` ```ade-question ` 블록을 찾는 정규식도 바꿨다.\n\n확인했다.", "정하지 못한 것이 없어 ```ade-question``` 블록은 쓰지 않았다.\n\n- 테스트를 돌렸다",
            "물을 것이 없어 ```ade-question 은 쓰지 않았다.", "여는 줄을 ```` ```ade-question ```` 로 바꿨다", "```kotlin\nval OPEN = \"```ade-question\"\n```\n끝", "`val OPEN = \"```ade-question\"`를 지웠다",
            "- ````markdown\n  ${block(json).replace("\n", "\n  ")}\n  ````\n- 테스트를 통과했다.", "- ```sh\n  x\n  ```\n\n````markdown\n${block(json)}\n````\n\n끝",
            "한 줄로 적은 ` ```ade-question $json ``` ` 도 읽게 고쳤다.\n\n통과했다.",
            "```ade-question 블록은 쓰지 않았다.\n\n```bash\n./gradlew test\n```\n\n모두 통과했다.", "- ```ade-question 읽는 코드를 고쳤다\n\n```bash\n./gradlew test\n```",
            "이제 agent는 응답 끝에 ```ade-question\n블록을 붙여 묻는다.\n\n```bash\n./gradlew test\n```\n모두 통과했다.",
            "```diff\n+${block(json).replace("\n", "\n+")}\n```\n\n통과했다.", "```diff\n- ${block(json).replace("\n", "\n- ")}\n```\n\n통과했다.",
            "| 파일 | 한 일 |\n|---|---|\n| a.kt | ```ade-question 을 찾는다 |", "> ````md\n> ${block(json).replace("\n", "\n> ")}\n> ````\n끝",
        ).forEach { assertNull(AgentQuestion.read(it, JsonMapper()), it) }
    }

    @Test
    @DisplayName("질문 뒤에 표시를 다시 말하거나 질문의 글에 표시가 들어 있어도 질문을 온전히 읽는다")
    fun keepsWhole() {
        assertEquals("지난 토큰을 어떻게 할까?", read("절반.\n${block(json)}\n위의 ```ade-question 블록에 답해 주면 이어 간다.").content.question)
        listOf("```ade-question 모양을 바꿀까?", "```bash 를 쓸까?", "{ 하나만 둘까? \\\" }").forEach { text ->
            val body = "{\"question\": \"$text\", \"options\": [\"a\", \"b\"]}"
            listOf(block(body), "```ade-question $body\n```", "```ade-question $body```").forEach {
                assertEquals("${text.replace("\\", "")} 2", read(it).content.let { content -> "${content.question} ${content.options.size}" }, it)
            }
        }
    }

    @Test
    @DisplayName("같은 표시가 끝없이 이어진 응답도 바로 읽는다")
    fun readsLongResponse() {
        val length = 1_000_000
        listOf(
            "`".repeat(length), "~".repeat(length), "```" + " ".repeat(length), " ".repeat(length), "> ".repeat(length / 2), "\n".repeat(length), "```\nabc\n```\n".repeat(length / 12), "~~~\n".repeat(length / 4),
            "```ade-question\n".repeat(length / 16), "```ade-question {".repeat(length / 17), "질문 ```ade-question\n".repeat(length / 19), "```ade-question 질문\n글\n".repeat(length / 21), "`a` ".repeat(length / 4) + "```ade-question", "```ade-question\n{\n".repeat(length / 18), "~~~\n```ade-question\n~~~\nx\n".repeat(length / 26),
        ).forEach { text ->
            assertTimeoutPreemptively(Duration.ofSeconds(5), { AgentQuestion.read(text, JsonMapper()) }, text.take(30))
        }
    }

    // 읽지 못하고 지나치면 정하지 않은 채로 PR이 열린다.
    @Test
    @DisplayName("한 줄에 적거나 목록, 인용 안에 적거나 이름이나 여닫는 표시가 조금 달라도 묻는 것으로 읽는다")
    fun toleratesSloppyFences() {
        listOf(
            "고쳤다\n```ade-question $json```", "고쳤다\n```ade-question $json ```", "고쳤다\n- ```ade-question\n  $json\n  ```", "1. ```ade-question\n   $json\n   ```",
            "고쳤다\n> ```ade-question\n> $json\n> ```", "```ADE-QUESTION\n$json\n```", "```ade_question\n$json\n```", "```json ade-question\n$json\n```", "질문이다: ```ade-question\n$json\n```",
            "**```ade-question**\n$json\n```", "~~~\n로그\n```ade-question\n$json\n```", "````text\n로그\n```\n\n${block(json)}", "````markdown\n고쳤다\n${block(json)}\n````",
            "- ```kotlin\n  val a = 1\n  ```\n- ```ade-question\n  $json\n  ```\n\n답을 주면 이어 간다.", "로그: ```\nx\n```\n질문: ```ade-question\n$json\n```\n\n답을 주면 이어 간다.",
            "저장소를 정해야 한다: `config.yml` ${block(json)}", "저장소를 정해야 한다: `config.yml` ```ade-question $json```", "```kotlin\nval a = 1\n``` ${block(json)}",
            "```diff\n-a\n+b\n```\n- ```ade-question\n  $json\n  ```\n\n답을 주면 이어 간다.",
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
        listOf("```ade-question 지난 토큰을 버릴까?\n```", "질문: ```ade-question\n지난 토큰을 버릴까?\n```", "```ade-question 지난 토큰을 버릴까?\n```\n끝").forEach {
            assertEquals("지난 토큰을 버릴까?", read("절반 했다.\n\n$it").content.background, it)
        }
        assertEquals("무엇으로 할까?\n1. MySQL\n2. Postgres", read("절반 했다.\n```ade-question 무엇으로 할까?\n1. MySQL\n2. Postgres\n```\n끝").content.background)
        assertEquals("""{"question": "블록(```)을 지울까 "둘"까?"}""", read("앞\n```ade-question {\"question\": \"블록(```)을 지울까 \"둘\"까?\"} ```\n뒤").content.background)
        val oneLine: AgentQuestion = read("앞\n```ade-question {\"question\": \"버릴까?\",}```\n중요한 뒤\n\n```kotlin\nval a = 1\n```")
        assertTrue("중요한 뒤" in oneLine.notes && "중요한 뒤" !in oneLine.content.background.orEmpty(), oneLine.notes)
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
