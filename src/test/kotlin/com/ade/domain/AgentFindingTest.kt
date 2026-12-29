package com.ade.domain

import java.time.Duration
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTimeoutPreemptively
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import tools.jackson.databind.json.JsonMapper

class AgentFindingTest {
    @Test
    @DisplayName("보여 준 모양을 읽는다. 여럿이면 모두 읽고, 배열로 적거나 이름을 조금 다르게 적어도 읽는다")
    fun reads() {
        val example: String = AgentFinding.EXAMPLE
        assertEquals(listOf("진짜 문제 | 어떤 상황에서 무엇이 잘못되는지와 어떻게 되어야 하는지 | src/auth/Login.kt:42 여기에서 본 것"), read("보았다.\n\n${example.replace("무엇이 문제인지 한 문장", "진짜 문제")}"))
        // 채우지 않고 그대로 옮겨 적은 것은 문제가 아니다.
        assertEquals(emptyList<String>(), read(example))
        assertEquals(listOf("가 | 나 | a.kt:1"), read("```ade-finding\n${json()}\n```"))
        assertEquals(listOf("하나 | 나 | a.kt:1", "둘 | 나 | a.kt:1"), read("```ade-finding\n${json("하나")}\n```\n글\n~~~ ADE_findings\n${json("둘")}\n~~~"))
        assertEquals(listOf("하나 | 나 | a.kt:1", "둘 | 나 | a.kt:1"), read("```json ade-finding\n[${json("하나")}, ${json("둘")}]\n```"))
        assertEquals(listOf("가 | 나 | a.kt:1, b.kt"), read("```ade-finding\n${json(evidence = "[\"a.kt:1\", 3, \"\", \"b.kt\"]")}\n```"))
        // 글 안에 code block이 있어도 JSON의 글자라 끊기지 않는다.
        assertEquals(listOf("가 | ```\\ncode\\n``` | a.kt:1"), read("```ade-finding\n${json(body = "```\\\\ncode\\\\n```")}\n```"))
    }

    @Test
    @DisplayName("깨졌거나, 빠진 것이 있거나, 인용하거나 예로 든 것은 읽지 않는다. 하나라도 빠진 배열은 모두 읽지 않아 응답에 그대로 남는다")
    fun rejects() {
        listOf(
            "", "ade-finding", json(), "```json\n${json()}\n```", "```ade-finding\n```", "```ade-finding\n{깨졌다\n```", "```ade-finding\n${json(evidence = "[]")}\n```", "```ade-finding\n${json(title = " ")}\n```",
            "```ade-finding\n{\"title\": \"가\", \"evidence\": [\"a.kt\"]}\n```", "```ade-finding\n[${json()}, {\"title\": \"나\"}]\n```", "```ade-finding\n${json(title = "가\\u0000")}\n```", "```ade-finding\n${json(title = "\\ud800")}\n```",
            "> ```ade-finding\n> ${json()}\n> ```", "````\n```ade-finding\n${json()}\n```\n````", "```ade-finding\n[]\n```",
        ).forEach { assertEquals(emptyList<String>(), read(it), it) }
    }

    @Test
    @DisplayName("깊이 겹치거나 아주 긴 응답도 금방 끝나고 예외를 던지지 않는다")
    fun survivesHugeText() {
        listOf("```ade-finding\n${"[".repeat(200_000)}\n```", "```ade-finding\n".repeat(50_000), "`".repeat(500_000), "```ade-finding\n${json(title = "가".repeat(500_000))}\n```").forEach { text ->
            assertTimeoutPreemptively(Duration.ofSeconds(10)) { read(text) }
        }
    }

    private fun read(text: String): List<String> = AgentFinding.find(text.lines(), JSON_MAPPER).values.flatten().map { "${it.title} | ${it.body.replace("\n", "\\n")} | ${it.evidence.joinToString()}" }

    private fun json(title: String = "가", body: String = "나", evidence: String = "\"a.kt:1\""): String = """{"title": "$title", "body": "${body.replace("\\\\n", "\\n")}", "evidence": $evidence}"""

    companion object {
        private val JSON_MAPPER: JsonMapper = JsonMapper.builder().build()
    }
}
