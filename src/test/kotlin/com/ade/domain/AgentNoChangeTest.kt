package com.ade.domain

import java.time.Duration
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTimeoutPreemptively
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import tools.jackson.databind.json.JsonMapper

class AgentNoChangeTest {
    @Test
    @DisplayName("보여 준 모양을 읽는다. 이름이나 자리를 조금 다르게 적어도 읽고, 여럿이면 마지막 것이다")
    fun readsClaim() {
        assertEquals("ALREADY_DONE [src/auth/Login.kt:42 이미 구현되어 있는 내용] 변경할 내용이 없는 이유", read("보았다.\n\n${AgentNoChange.EXAMPLE}"))
        listOf(
            "```ade-no-change\n$JSON\n```", "~~~ ADE_no_changes\n$JSON\n~~~", "```json ade-no-change\n$JSON\n```", "````ade-no-change\n$JSON\n````", "- ```ade-no-change\n  $JSON\n  ```",
            "1. 답\n   1. ```ade-no-change\n      $JSON\n      ```", "```ade-no-change $JSON```", "```ade-no-change\r\n$JSON\r\n```\r\n끝", "```ade-no-change\n$JSON", "```ade-no-change\n$JSON\n이어서 {설명}", "```ade-no-change\n$JSON\n\n```kotlin\n}\n```",
            "```ade-no-change\n{깨졌다\n```\n```ade-no-change\n$JSON\n```", "```ade-no-change\n${JSON.replace("답했다", "앞의 것")}\n```\n```ade-no-change\n$JSON\n```",
            "```kotlin\ncode\n```\n~~~\n```\n~~~\n```한 줄``` 뒤\n```ade-no-change\n$JSON\n```",
            // 뒤에 인용하거나 예로 든 것은 답이 아니다.
            "```ade-no-change\n$JSON\n```\n이슈의 글\n> ```ade-no-change\n> $DONE\n> ```\n````\n```ade-no-change\n$DONE\n```\n````",
        ).forEach { assertEquals("EXPLAINED [README.md] 답했다", read(it), it) }
        assertEquals("UNSURE [] null", read("```ade-no-change\n{\"result\": \"unsure\"}\n```"))
        assertEquals("ALREADY_DONE [a.kt, b.kt:1 두 줄] null", read("```ade-no-change\n{\"result\": \"already-done\", \"evidence\": [\"a.kt\", 3, null, \"b.kt:1\\n두 줄\", \"a.kt\", \" \"], \"reason\": {}}\n```"))
    }

    @Test
    @DisplayName("적지 않았거나 읽을 수 없거나 DB에 넣을 수 없으면 없는 것이다")
    fun rejectsUnreadable() {
        listOf(
            null, "", "이미 되어 있다", "`ade-no-change`를 쓰지 않았다", JSON, "```json\n$JSON\n```", "```ade-no-change-x\n$JSON\n```", "```ade-no-change\n```", "```ade-no-change\n{\"result\": \"DONE\"}\n```",
            "```ade-no-change\n{\"result\": \"ALREADY_DONE|EXPLAINED|UNSURE\"}\n```", "```ade-no-change\n[1]\n```", "```ade-no-change\n}{\n```", "```ade-no-change\n$JSON $JSON x}\n```".replace("$JSON $JSON", "{\"result\": 1"),
        ).forEach { assertNull(read(it), it) }
        assertEquals("EXPLAINED [] null", read("```ade-no-change\n{\"result\": \"EXPLAINED\", \"evidence\": \"a\\u0000b\", \"reason\": \"\\ud800\"}\n```"))
        assertEquals(4000, AgentNoChange.read("```ade-no-change\n{\"result\": \"EXPLAINED\", \"reason\": \"${"a".repeat(9000)}\"}\n```", JSON_MAPPER)!!.reason!!.length)
        assertEquals(10, AgentNoChange.read("```ade-no-change\n{\"result\": \"EXPLAINED\", \"evidence\": [${(1..50).joinToString { "\"f$it\"" }}]}\n```", JSON_MAPPER)!!.evidence.size)
    }

    @Test
    @DisplayName("인용이나 다른 code block 안에만 있거나, 마지막 것이 깨졌거나, 여럿의 result가 다르면 읽지 않는다")
    fun rejectsAmbiguous() {
        listOf(
            "> ```ade-no-change\n> $JSON\n> ```", "- > ```ade-no-change\n  > $JSON\n  > ```", "이렇게 적는다.\n````markdown\n```ade-no-change\n$JSON\n```\n````", "~~~\n```ade-no-change\n$JSON\n```\n~~~", "- ````\n  ```ade-no-change\n  $JSON\n  ```\n  ````",
            "```ade-no-change\n$JSON\n```\n다시 보니 아니다.\n```ade-no-change\n{깨졌다\n```", "```ade-no-change\n$JSON\n```\n```ade-no-change\n$DONE\n```", "```ade-no-change\n$DONE\n```\n```ade-no-change\n$JSON\n```", "```ade-no-change\n$DONE\n$JSON\n```",
        ).forEach { assertNull(read(it), it) }
    }

    @Test
    @DisplayName("사람이 읽을 글에서는 그 모양만 뺀다. 닫지 않았어도 뒤의 글은 남긴다")
    fun removes() {
        assertEquals("앞\n\n뒤", AgentNoChange.remove("앞\n\n```ade-no-change\n$JSON\n```\n\n뒤"))
        assertEquals("", AgentNoChange.remove("```ade-no-change\n$JSON"))
        assertEquals("앞 `ade-no-change`\n\n\n\n```\ncode\n```", AgentNoChange.remove("앞 `ade-no-change`\n\n\n\n```\ncode\n```"))
        assertEquals("앞\n\n- 고쳤다", AgentNoChange.remove("앞\n```ade-no-change\n$JSON\n\n- 고쳤다"))
        assertEquals("앞\n고쳤다\n```kotlin\ncode\n```\n뒤", AgentNoChange.remove("앞\n```ade-no-change\n{\n\"result\": \"UNSURE\"\n}\n고쳤다\n```kotlin\ncode\n```\n뒤"))
        listOf("앞\n```ade-no-change 는 쓰지 않는다.\n\n- 고쳤다", "> ```ade-no-change\n> $JSON\n> ```\n뒤", "````\n```ade-no-change\n$JSON\n```\n````\n뒤").forEach { assertEquals(it, AgentNoChange.remove(it)) }
        assertNull(AgentNoChange.remove(null))
    }

    @Test
    @DisplayName("이상하게 긴 응답도 바로 끝난다")
    fun isFast() {
        assertTimeoutPreemptively(Duration.ofSeconds(5)) {
            listOf("`".repeat(300_000), " ".repeat(300_000), "```ade-no-change\n".repeat(20_000), "```ade-no-change {".repeat(20_000), "> ".repeat(200_000), "1.".repeat(200_000), "```\n".repeat(50_000), "```ade-no-change\n가\n".repeat(20_000), "\n".repeat(300_000)).forEach {
                read(it)
                AgentNoChange.remove(it)
            }
        }
    }

    private fun read(response: String?): String? = AgentNoChange.read(response, JSON_MAPPER)?.let { "${it.claim} ${it.evidence} ${it.reason}" }

    companion object {
        private val JSON_MAPPER: JsonMapper = JsonMapper.builder().build()
        private const val JSON = "{\"result\": \"EXPLAINED\", \"evidence\": [\"README.md\"], \"reason\": \"답했다\"}"
        private const val DONE = "{\"result\": \"ALREADY_DONE\", \"evidence\": [\"README.md\"]}"
    }
}
