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
    @DisplayName("보여 준 모양을 읽는다. 이름이나 자리를 조금 다르게 적어도 읽고, 여럿이면 읽을 수 있는 마지막 것이다")
    fun readsClaim() {
        assertEquals("ALREADY_DONE [src/auth/Login.kt:42 무엇이 되어 있는지] 왜 바꿀 것이 없는지", read("보았다.\n\n${AgentNoChange.EXAMPLE}"))
        listOf(
            "```ade-no-change\n$JSON\n```", "~~~ ADE_no_changes\n$JSON\n~~~", "```json ade-no-change\n$JSON\n```", "````ade-no-change\n$JSON\n````", "- ```ade-no-change\n  $JSON\n  ```",
            "> ```ade-no-change\n> $JSON\n> ```", "```ade-no-change $JSON```", "```ade-no-change\r\n$JSON\r\n```\r\n끝", "```ade-no-change\n$JSON", "앞\n```ade-no-change\n$JSON\n```\n뒤\n```ade-no-change\n{깨졌다\n```",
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
    @DisplayName("사람이 읽을 글에서는 그 모양만 뺀다")
    fun removes() {
        assertEquals("앞\n\n뒤", AgentNoChange.remove("앞\n\n```ade-no-change\n$JSON\n```\n\n뒤"))
        assertEquals("", AgentNoChange.remove("```ade-no-change\n$JSON"))
        assertEquals("앞 `ade-no-change`\n\n\n\n```\ncode\n```", AgentNoChange.remove("앞 `ade-no-change`\n\n\n\n```\ncode\n```"))
        assertNull(AgentNoChange.remove(null))
    }

    @Test
    @DisplayName("이상하게 긴 응답도 바로 끝난다")
    fun isFast() {
        assertTimeoutPreemptively(Duration.ofSeconds(5)) {
            listOf("`".repeat(300_000), " ".repeat(300_000), "```ade-no-change\n".repeat(20_000), "```ade-no-change {".repeat(20_000), "> ".repeat(200_000), "\n".repeat(300_000)).forEach {
                read(it)
                AgentNoChange.remove(it)
            }
        }
    }

    private fun read(response: String?): String? = AgentNoChange.read(response, JSON_MAPPER)?.let { "${it.claim} ${it.evidence} ${it.reason}" }

    companion object {
        private val JSON_MAPPER: JsonMapper = JsonMapper.builder().build()
        private const val JSON = "{\"result\": \"EXPLAINED\", \"evidence\": [\"README.md\"], \"reason\": \"답했다\"}"
    }
}
