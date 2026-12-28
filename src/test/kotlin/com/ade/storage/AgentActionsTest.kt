package com.ade.storage

import com.ade.domain.AgentAction
import com.ade.domain.ModelPrice
import java.io.ByteArrayOutputStream
import java.math.BigDecimal
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import tools.jackson.databind.json.JsonMapper

// 두 CLI의 출력에서 agent가 한 일을 읽는다. 다듬고 가리는 것은 ActivityTrailTest가 본다.
class AgentActionsTest {
    private val json: JsonMapper = JsonMapper.builder().build()
    private val seen: MutableList<AgentAction> = mutableListOf()
    private val told: List<String> get() = seen.map { "${it.kind} ${it.target}" }

    @Test
    @DisplayName("Claude Code의 도구를 한 일로 바꾼다. 작업 공간 안의 경로는 상대 경로고, 파일의 내용은 읽지 않는다")
    fun readsClaudeTools() {
        val output = ClaudeOutput(json) { seen += it }
        output.accept(
            message(
                """{"type":"text","text":"읽어 보겠다"}""",
                tool("Read", """{"file_path":"/workspace/src/Login.kt","limit":10}"""),
                tool("Edit", """{"file_path":"/workspace/a.kt","old_string":"private-old","new_string":"private-new"}"""),
                tool("Write", """{"file_path":"/tmp/b.kt","content":"private-content"}"""),
            ),
        )
        output.accept(message(tool("NotebookEdit", """{"notebook_path":"/workspace/n.ipynb","new_source":"private-source"}""")))
        output.accept(message(tool("Grep", """{"pattern":"TODO","path":"/workspace/src"}"""), tool("Glob", """{"pattern":"**/*.kt"}""")))
        output.accept(message(tool("Bash", """{"command":"./gradlew test\nls","description":"테스트"}"""), tool("WebFetch", """{"url":"https://example.com"}""")))

        assertEquals(
            listOf(
                "READ src/Login.kt", "EDIT a.kt", "WRITE /tmp/b.kt", "EDIT n.ipynb", "SEARCH TODO", "SEARCH **/*.kt",
                "COMMAND ./gradlew test\nls", "OTHER WebFetch",
            ),
            told,
        )
        assertFalse("private" in told.toString())
    }

    @Test
    @DisplayName("같은 도구 호출이 다시 와도 한 번만 세고, 사용량은 전처럼 읽는다")
    fun countsClaudeToolOnce() {
        val output = ClaudeOutput(json) { seen += it }
        repeat(2) { output.accept(message(tool("Read", """{"file_path":"/workspace/a"}""", id = "toolu_1"))) }

        assertEquals(listOf("READ a"), told)
        assertEquals(5, output.usage.models.single().inputTokens)
    }

    @Test
    @DisplayName("모르는 모양과 깨진 출력은 넘어간다. 아는 도구인데 값이 빠졌으면 비워 둔다")
    fun toleratesOddClaudeOutput() {
        val output = ClaudeOutput(json) { seen += it }
        listOf(
            "JSON이 아니다", "[]", "null", """{"type":"assistant"}""", """{"type":"assistant","message":null}""", """{"type":"assistant","message":{"content":"글"}}""",
            """{"type":"assistant","message":{"content":[null,1,"글",[],{"type":"tool_use2"}]}}""", """{"type":"user","message":{"content":[{"type":"tool_use","name":"Read"}]}}""",
        ).forEach { output.accept(it) }
        assertEquals(emptyList<String>(), told)

        output.accept(message(tool("Read", "{}"), tool("Bash", "null"), tool("Edit", """{"file_path":7}"""), """{"type":"tool_use"}"""))
        assertEquals(listOf("READ null", "COMMAND null", "EDIT null", "OTHER null"), told)
    }

    @Test
    @DisplayName("Codex가 시작한 도구를 한 일로 바꾼다. 명령으로 파일을 읽거나 찾았으면 그렇게 적고, 감싼 shell은 뺀다")
    fun readsCodexItems() {
        val session = session()
        listOf(
            """{"type":"commandExecution","command":"/bin/bash -lc 'cat src/Login.kt'","commandActions":[{"type":"read","command":"cat src/Login.kt","name":"Login.kt","path":"/workspace/src/Login.kt"}]}""",
            """{"type":"commandExecution","command":"/bin/bash -lc 'rg TODO src'","commandActions":[{"type":"search","command":"rg TODO src","query":"TODO","path":"src"}]}""",
            """{"type":"commandExecution","command":"/bin/bash -lc 'ls src'","commandActions":[{"type":"listFiles","command":"ls src","path":"/workspace/src"}]}""",
            """{"type":"commandExecution","command":"/bin/bash -lc './gradlew test'","commandActions":[{"type":"unknown","command":"./gradlew test"}]}""",
            """{"type":"commandExecution","command":"/bin/bash -lc 'cat a && cat b'","commandActions":[{"type":"read","command":"cat a","path":"a"},{"type":"read","command":"cat b","path":"b"}]}""",
            """{"type":"commandExecution","command":"bash -c \"echo \\\"a\\\" \\${'$'}HOME\""}""",
            """{"type":"commandExecution","command":"/bin/bash -c ls"}""",
            """{"type":"fileChange","changes":[{"path":"/workspace/New.kt","kind":{"type":"add"},"diff":"private-new"}]}""",
            """{"type":"fileChange","changes":[{"path":"/workspace/a.kt","kind":{"type":"update","move_path":null},"diff":"private"},{"path":"/workspace/b.kt","kind":{"type":"add"}}]}""",
            """{"type":"mcpToolCall","server":"s","tool":"search_docs","arguments":{"q":"private"}}""",
        ).forEach { session.accept(started(it)) }

        assertEquals(
            listOf(
                "READ src/Login.kt", "SEARCH TODO", "SEARCH src", "COMMAND ./gradlew test", "COMMAND cat a && cat b", "COMMAND echo \"a\" ${'$'}HOME", "COMMAND ls",
                "WRITE New.kt", "EDIT a.kt 외 1개", "OTHER search_docs",
            ),
            told,
        )
        assertFalse("private" in told.toString())
    }

    @Test
    @DisplayName("Codex의 말과 끝났다는 알림, 모르는 모양은 넘어간다")
    fun toleratesOddCodexOutput() {
        val session = session()
        listOf("""{"type":"agentMessage","text":"글"}""", """{"type":"reasoning"}""", """{"type":"new-kind"}""", "null", "[]", "7", "{}").forEach { session.accept(started(it)) }
        listOf("JSON이 아니다", """{"method":"item/started"}""", """{"method":"item/started","params":null}""", """{"method":"item/completed","params":{"item":{"type":"commandExecution","command":"ls"}}}""")
            .forEach { session.accept(it) }
        assertEquals(emptyList<String>(), told)

        listOf("""{"type":"commandExecution"}""", """{"type":"commandExecution","command":"ls","commandActions":"글"}""", """{"type":"commandExecution","command":"ls","commandActions":[null]}""", """{"type":"fileChange","changes":[]}""", """{"type":"fileChange","changes":[1]}""")
            .forEach { session.accept(started(it)) }
        assertEquals(listOf("COMMAND null", "COMMAND ls", "COMMAND ls", "EDIT null", "EDIT null"), told)
    }

    @Test
    @DisplayName("아주 긴 명령도 그대로 넘긴다. 자르는 것은 가린 뒤에 한다")
    fun keepsLongCommand() {
        val command: String = "echo " + "x".repeat(1_000_000)
        ClaudeOutput(json) { seen += it }.accept(message(tool("Bash", """{"command":"$command"}""")))
        assertTrue(seen.single().target == command)
    }

    private var ids = 0

    private fun tool(name: String, input: String, id: String = "toolu_${ids++}") = """{"type":"tool_use","id":"$id","name":"$name","input":$input}"""

    private fun message(vararg content: String) =
        """{"type":"assistant","message":{"id":"msg_1","model":"m","content":[${content.joinToString(",")}],"usage":{"input_tokens":5,"output_tokens":1}}}"""

    private fun started(item: String) = """{"method":"item/started","params":{"threadId":"t","turnId":"u","item":$item}}"""

    private fun session(): CodexSession {
        val price = ModelPrice(BigDecimal.ONE, BigDecimal.ONE, BigDecimal.ONE, BigDecimal.ONE)
        return CodexSession(ByteArrayOutputStream(), json, "m", price, BigDecimal.ONE, input = emptyList(), onViolation = {}, onAction = { seen += it })
    }
}
