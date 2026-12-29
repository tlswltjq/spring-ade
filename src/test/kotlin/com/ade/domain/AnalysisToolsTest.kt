package com.ade.domain

import com.ade.FakeRepositorySnapshots
import java.sql.SQLNonTransientConnectionException
import java.time.Instant
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.springframework.dao.DataAccessResourceFailureException
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper

// 실제 git으로 읽는 것은 GitRepositorySnapshotsTest가 본다.
class AnalysisToolsTest {
    private val json: JsonMapper = JsonMapper.builder().build()
    private val snapshots = FakeRepositorySnapshots()
    private val snapshot = RepositorySnapshot(RepositoryRef("octo/sample"), FakeRepositorySnapshots.COMMIT)
    private var findIssue: (Int) -> Issue? = { null }
    private val tools = AnalysisTools(
        snapshots,
        object : IssueReader {
            override fun find(repository: RepositoryRef, number: Int, task: TaskId?): Issue? {
                assertEquals("octo/sample", repository.name)
                return findIssue(number)
            }
        },
        json,
    )

    @Test
    @DisplayName("도구는 읽는 것 네 개뿐이고, schema는 정해 둔 인자만 받는다")
    fun describesTools() {
        assertEquals(listOf("list_files", "read_file", "search_text", "read_issue"), tools.specs.map { it.name })
        tools.specs.forEach { spec ->
            val schema: JsonNode = json.readTree(spec.inputSchema)
            assertEquals("object", schema.get("type").stringValue())
            assertFalse(schema.get("additionalProperties").booleanValue())
            assertTrue(schema.get("required").values().all { schema.get("properties").has(it.stringValue()) })
        }
    }

    @Test
    @DisplayName("모델이 잘못 부르면 예외 대신 이유를 돌려준다")
    fun explainsBadCalls() {
        listOf(
            "read_file" to "", "read_file" to "{", "read_file" to "[]", "read_file" to "\"README.md\"", "read_file" to "null", "read_file" to "{} {}",
            "read_file" to "{}", "read_file" to """{"path": null}""", "read_file" to """{"path": 1}""", "read_file" to """{"path": ["README.md"]}""",
            "read_file" to """{"path": "README.md", "mode": "raw"}""",
            "read_file" to """{"path": "README.md", "start_line": 0}""", "read_file" to """{"path": "README.md", "start_line": "1"}""",
            "read_file" to """{"path": "README.md", "start_line": 1.5}""", "read_file" to """{"path": "README.md", "start_line": 99999999999}""",
            "read_file" to """{"path": "README.md", "start_line": 2}""",
            "list_files" to """{"recursive": "yes"}""", "list_files" to """{"directory": "none"}""",
            "search_text" to "{}", "search_text" to """{"text": ""}""", "search_text" to """{"text": "a\nb"}""", "search_text" to """{"text": "a\u0000"}""",
            "search_text" to """{"text": "${"a".repeat(201)}"}""",
            "search_text" to """{"text": "\ud83d"}""", "read_file" to """{"path": "\ud83d/x"}""", "list_files" to """{"directory": "src/\ud83d/a"}""",
            "read_issue" to """{"number": -1}""", "read_issue" to """{"number": "1"}""", "read_issue" to "{}",
            "write_file" to """{"path": "README.md"}""",
        ).forEach { (name, arguments) ->
            val result: String = tools.execute(ToolCall("call-1", name, arguments), snapshot)
            assertTrue(result.startsWith("오류: "), "$name $arguments: $result")
        }
        assertEquals("1\t# sample", call("read_file", """{"path": "README.md", "start_line": null}"""))
    }

    @Test
    @DisplayName("긴 파일은 줄 수와 글자 수의 상한에서 자르고, 알려 준 줄부터 이어 읽으면 빠지거나 겹치지 않는다")
    fun continuesLongFiles() {
        snapshots.files["lines.txt"] = (1..2500).joinToString("\n") { "줄 $it" }
        snapshots.files["wide.txt"] = (1..50).joinToString("\r\n") { "$it".padEnd(1900, '.') }

        mapOf("lines.txt" to 2500, "wide.txt" to 50).forEach { (path, total) ->
            val lines: MutableList<String> = mutableListOf()
            var next: Int? = 1
            var calls = 0
            while (next != null) {
                val result: String = call("read_file", """{"path": "$path", "start_line": $next}""")
                assertTrue(result.length < 30_200, "${result.length}")
                next = Regex("start_line을 (\\d+)로").find(result)?.groupValues?.get(1)?.toInt()
                lines += if (next == null) result.lines() else result.lines().dropLast(1)
                calls++
            }
            assertTrue(calls > 1)
            assertEquals((1..total).toList(), lines.map { it.substringBefore('\t').toInt() })
        }
    }

    @Test
    @DisplayName("아주 긴 줄은 자른다. 글자 하나의 가운데를 자르지 않는다")
    fun cutsLongLines() {
        snapshots.files["emoji.txt"] = "a" + "\uD83D\uDE00".repeat(3000) + "needle"

        val read: String = call("read_file", """{"path": "emoji.txt"}""")
        val found: String = call("search_text", """{"text": "needle"}""")

        assertTrue(read.endsWith("(긴 줄의 뒤를 잘랐다. 전체는 6007자다.)") && read.length < 2100)
        assertTrue(found.contains("needle") && found.length < 400)
        listOf(read, found).forEach { assertEquals(it, String(it.toByteArray())) }
    }

    @Test
    @DisplayName("파일이 많은 목록도 이어 볼 수 있다")
    fun continuesLongList() {
        (1..1500).forEach { snapshots.files["dir/${"%04d".format(it)}.txt"] = "" }

        val first: List<String> = call("list_files", """{"directory": "dir"}""").lines()
        assertEquals(1001, first.size)
        assertTrue(first.last().contains("start_line을 1001로"))
        val second: List<String> = call("list_files", """{"directory": "dir", "start_line": 1001}""").lines()
        assertEquals((1001..1500).map { "dir/$it.txt" }, second)
    }

    @Test
    @DisplayName("경로가 아주 길어도 목록과 찾은 결과는 글자 수의 상한을 넘지 않는다")
    fun boundsLongPaths() {
        val name: String = "d".repeat(40_000)
        (1..100).forEach { snapshots.files["$name/$it.txt"] = "needle" }

        val found: String = call("search_text", """{"text": "needle"}""")
        assertTrue(found.length < 30_200 && found.contains("여기까지만"), "${found.length}")
        // 첫 줄은 README.md다. 긴 경로인 줄에서 시작해도 다음 줄로 넘어간다.
        val listed: String = call("list_files", """{"recursive": true, "start_line": 2}""")
        assertTrue(listed.length < 30_200 && Regex("start_line을 (\\d+)로").find(listed)!!.groupValues[1].toInt() > 2, "${listed.length}")
    }

    @Test
    @DisplayName("글자 파일로 본 파일에 NUL이 들어 있으면 바꾸고, 찾는 데 오래 걸리면 범위를 좁히라고 한다")
    fun handlesOddSearches() {
        snapshots.files["odd.txt"] = "needle\u0000"
        assertEquals("odd.txt:1: needle\uFFFD", call("search_text", """{"text": "needle"}"""))

        snapshots.onSearch = { throw SearchTimeoutException(IllegalStateException("git grep: 60초 안에 끝나지 않았다")) }
        val slow: String = call("search_text", """{"text": "needle"}""")
        assertTrue(slow.startsWith("오류: ") && slow.contains("좁혀") && !slow.contains("git"), slow)
    }

    @Test
    @DisplayName("이슈는 저장소에 권한이 있는 사람이 쓴 글만 보여 준다")
    fun showsTrustedIssueTextOnly() {
        val comments: List<IssueComment> = listOf("NONE" to "외부인의 댓글", "MEMBER" to "구성원의 댓글")
            .map { (association, body) -> IssueComment(body, IssueAuthor("someone", association), Instant.EPOCH) }
        findIssue = { number ->
            when (number) {
                1 -> Issue(1, "제목 1", "본문", IssueAuthor("octo", "OWNER"), comments)
                2 -> Issue(2, "외부인의 제목", "외부인의 본문", IssueAuthor("someone", "CONTRIBUTOR"), comments)
                3 -> Issue(3, "긴 이슈", "본문\n".repeat(3000), IssueAuthor("octo", "OWNER"), emptyList())
                else -> null
            }
        }

        val trusted: String = call("read_issue", """{"number": 1}""")
        listOf("제목 1", "본문", "구성원의 댓글").forEach { assertTrue(trusted.contains(it), trusted) }
        assertFalse(trusted.contains("외부인"), trusted)

        val untrusted: String = call("read_issue", """{"number": 2}""")
        assertTrue(untrusted.startsWith("오류: "))
        assertFalse(untrusted.contains("외부인") || untrusted.contains("구성원의 댓글"), untrusted)

        assertTrue(call("read_issue", """{"number": 3}""").contains("start_line을 1001로"))
        assertTrue(call("read_issue", """{"number": 4}""").startsWith("오류: "))
    }

    @Test
    @DisplayName("GitHub에 닿지 않으면 이유를 돌려주고, 서버가 멈추는 중이면 InterruptedException을 던진다")
    fun distinguishesInterruption() {
        // 뒤의 것은 댓글이 서버의 답인지 견주다 DB가 끊긴 것이다.
        listOf(TaskPreparationException("GitHub에서 이슈를 읽지 못했습니다."), DataAccessResourceFailureException("끊겼다", SQLNonTransientConnectionException("Communications link failure", "08S01"))).forEach { failure ->
            findIssue = { throw failure }
            assertTrue(call("read_issue", """{"number": 1}""").startsWith("오류: "))
        }

        // HTTP client는 thread에 표시만 남기고 다른 예외를 던진다.
        findIssue = {
            Thread.currentThread().interrupt()
            throw TaskPreparationException("GitHub에서 이슈를 읽지 못했습니다.")
        }
        assertThrows(InterruptedException::class.java) { call("read_issue", """{"number": 1}""") }
    }

    private fun call(name: String, arguments: String): String = tools.execute(ToolCall("call-1", name, arguments), snapshot)
}
