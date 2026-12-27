package com.ade.domain

import com.ade.ConditionalOnWorker
import com.ade.domain.AnalysisToolNames.LIST_FILES
import com.ade.domain.AnalysisToolNames.READ_FILE
import com.ade.domain.AnalysisToolNames.READ_ISSUE
import com.ade.domain.AnalysisToolNames.SEARCH_TEXT
import com.ade.storage.isDatabaseOutage
import org.springframework.stereotype.Component
import tools.jackson.core.JacksonException
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper

// 이슈를 분석하는 모델이 저장소와 이슈를 읽는 도구. 쓰거나 실행하는 도구는 없다.
@Component
@ConditionalOnWorker
class AnalysisTools(
    private val snapshots: RepositorySnapshots,
    private val issueReader: IssueReader,
    private val jsonMapper: JsonMapper,
) {
    val specs: List<ToolSpec> = listOf(
        ToolSpec(
            LIST_FILES,
            "저장소의 폴더에 무엇이 있는지 본다. 경로는 저장소의 맨 위에서 시작한다. 폴더는 끝에 /가 붙는다.",
            """
            {
              "type": "object",
              "properties": {
                "directory": {"type": "string", "description": "볼 폴더. 예: src/main. 없으면 저장소의 맨 위다."},
                "recursive": {"type": "boolean", "description": "true면 하위 폴더의 파일까지 모두 본다. 없으면 false다."},
                "start_line": {"type": "integer", "minimum": 1, "description": "목록이 잘렸을 때 이어 볼 줄. 없으면 1이다."}
              },
              "required": [],
              "additionalProperties": false
            }
            """.trimIndent(),
        ),
        ToolSpec(
            READ_FILE,
            "저장소의 파일을 읽는다. 줄마다 앞에 줄 번호와 tab이 붙는다.",
            """
            {
              "type": "object",
              "properties": {
                "path": {"type": "string", "description": "파일의 경로. 저장소의 맨 위에서 시작한다. 예: src/main/App.kt"},
                "start_line": {"type": "integer", "minimum": 1, "description": "읽기 시작할 줄. 없으면 1이다."}
              },
              "required": ["path"],
              "additionalProperties": false
            }
            """.trimIndent(),
        ),
        ToolSpec(
            SEARCH_TEXT,
            "저장소의 파일에서 글자가 그대로 든 줄을 찾는다. 정규식이 아니고, 대소문자를 구분한다. 결과는 \"경로:줄 번호: 내용\"이다.",
            """
            {
              "type": "object",
              "properties": {
                "text": {"type": "string", "description": "찾을 글자. 한 줄이다."},
                "directory": {"type": "string", "description": "찾을 폴더. 없으면 저장소 전체다."}
              },
              "required": ["text"],
              "additionalProperties": false
            }
            """.trimIndent(),
        ),
        ToolSpec(
            READ_ISSUE,
            "같은 저장소의 GitHub 이슈나 PR의 제목, 본문, 댓글을 읽는다. 저장소에 권한이 있는 사람이 쓴 글만 나온다. 줄마다 앞에 줄 번호와 tab이 붙는다.",
            """
            {
              "type": "object",
              "properties": {
                "number": {"type": "integer", "minimum": 1, "description": "이슈 번호"},
                "start_line": {"type": "integer", "minimum": 1, "description": "읽기 시작할 줄. 없으면 1이다."}
              },
              "required": ["number"],
              "additionalProperties": false
            }
            """.trimIndent(),
        ),
    )

    // 모델에 돌려줄 결과. 모델이 잘못 불렀으면 예외 대신 "오류: "로 시작하는 이유를 돌려주어 다시 부르게 한다.
    // git이 실패하는 것처럼 모델이 고칠 수 없는 오류는 예외다.
    fun execute(call: ToolCall, snapshot: RepositorySnapshot): String = try {
        when (call.name) {
            LIST_FILES -> listFiles(arguments(call, "directory", "recursive", "start_line"), snapshot)
            READ_FILE -> readFile(arguments(call, "path", "start_line"), snapshot)
            SEARCH_TEXT -> searchText(arguments(call, "text", "directory"), snapshot)
            READ_ISSUE -> readIssue(arguments(call, "number", "start_line"), snapshot)
            else -> reject("그런 도구는 없다. 쓸 수 있는 도구는 ${specs.joinToString { it.name }}다.")
        }
    } catch (e: ToolRejectedException) {
        "오류: ${e.message}"
    }

    private fun listFiles(arguments: Arguments, snapshot: RepositorySnapshot): String {
        val directory: String = directory(arguments, snapshot)
        val recursive: Boolean = arguments.boolean("recursive") ?: false
        val startLine: Int = arguments.positive("start_line") ?: 1
        val entries: Limited<RepositoryEntry> = snapshots.list(snapshot, directory, recursive)
        val lines: List<String> = entries.items.map {
            when (it.type) {
                EntryType.FILE -> it.path
                EntryType.DIRECTORY -> "${it.path}/"
                EntryType.SYMBOLIC_LINK -> "${it.path} (symbolic link라 읽을 수 없다)"
                EntryType.SUBMODULE -> "${it.path} (submodule이라 읽을 수 없다)"
            }
        }
        // git에는 아주 긴 경로도 넣을 수 있다.
        return page((if (entries.cut) lines + "(파일이 너무 많아 여기까지만 셌다. directory를 좁힌다.)" else lines).map { shorten(it) }, startLine)
    }

    private fun readFile(arguments: Arguments, snapshot: RepositorySnapshot): String {
        val path: String = arguments.string("path") ?: reject("path가 없다.")
        val startLine: Int = arguments.positive("start_line") ?: 1
        val file: RepositoryEntry = find(path, snapshot)
        when {
            file.type == EntryType.DIRECTORY -> reject("폴더다. ${LIST_FILES}로 본다.")
            file.size > MAX_FILE_BYTES -> reject("파일이 너무 커서 읽을 수 없다(${file.size} byte). ${SEARCH_TEXT}로 필요한 줄을 찾는다.")
        }
        val content: String = snapshots.read(snapshot, path)
        if ('\u0000' in content) reject("binary 파일이라 읽을 수 없다.")
        return if (content.isEmpty()) "(빈 파일이다.)" else page(numbered(content), startLine)
    }

    private fun searchText(arguments: Arguments, snapshot: RepositorySnapshot): String {
        val text: String = arguments.string("text") ?: reject("text가 없다.")
        when {
            text.isEmpty() -> reject("text가 비어 있다.")
            text.length > MAX_SEARCH_LENGTH -> reject("text가 너무 길다. ${MAX_SEARCH_LENGTH}자까지다.")
            // git은 줄마다 다른 글자로 보고 어느 하나라도 든 줄을 찾는다.
            text.any { it.isISOControl() && it != '\t' } -> reject("text에는 줄바꿈이나 제어 문자를 쓸 수 없다. 한 줄에 있는 글자만 찾는다.")
        }
        val directory: String = directory(arguments, snapshot)
        val matches: Limited<LineMatch> = try {
            snapshots.search(snapshot, directory, text, MAX_MATCHES)
        } catch (_: SearchTimeoutException) {
            reject("찾는 데 너무 오래 걸려 멈췄다. directory를 좁혀 다시 찾는다.")
        }
        if (matches.items.isEmpty()) return "(찾은 것이 없다.)"
        // git은 앞부분에 NUL이 없으면 글자 파일로 본다. 그 뒤에 든 NUL은 바꾼다.
        val lines: List<String> = matches.items.map { shorten("${it.path}:${it.line}: ${around(it.text, text)}").replace('\u0000', '\uFFFD') }
        val shown: List<String> = takeWithinLength(lines)
        return buildString {
            shown.forEach { appendLine(it) }
            if (matches.cut || shown.size < lines.size) append("(더 있지만 여기까지만 보여 준다. directory를 좁히거나 text를 길게 해서 다시 찾는다.)")
        }.trimEnd('\n')
    }

    private fun readIssue(arguments: Arguments, snapshot: RepositorySnapshot): String {
        val number: Int = arguments.positive("number") ?: reject("number가 없다.")
        val startLine: Int = arguments.positive("start_line") ?: 1
        val issue: Issue? = try {
            issueReader.find(snapshot.repository, number)
        } catch (e: Exception) {
            rethrowIfInterrupted(e)
            // 댓글을 견줄 DB가 끊긴 것도 이 이슈만 읽지 못한 것이다. 던지면 그때까지 분석한 것을 모두 잃는다.
            if (e !is TaskPreparationException && !isDatabaseOutage(e)) throw e
            reject("지금은 GitHub에서 이슈를 읽지 못한다.")
        }
        if (issue == null) reject("그런 이슈가 없다.")
        if (!issue.author.trusted) reject("이슈를 쓴 사람이 저장소의 소유자, 조직 구성원, 협업자가 아니라 보여 주지 않는다.")
        return page(numbered(issue.trustedText().trimEnd()), startLine)
    }

    // 폴더의 경로. 맨 위면 ""다. 목록에 나온 대로 끝에 /를 붙여도 된다.
    private fun directory(arguments: Arguments, snapshot: RepositorySnapshot): String {
        val argument: String = arguments.string("directory").orEmpty()
        if (argument.isEmpty()) return ""
        val path: String = if (argument.length > 1) argument.removeSuffix("/") else argument
        if (find(path, snapshot).type != EntryType.DIRECTORY) reject("폴더가 아니라 파일이다. ${READ_FILE}로 읽는다.")
        return path
    }

    // 파일이나 폴더를 찾는다. 읽을 수 없으면 이유를 알려 주고 거절한다.
    private fun find(path: String, snapshot: RepositorySnapshot): RepositoryEntry {
        pathProblem(path)?.let { reject(it) }
        snapshots.find(snapshot, path)?.let { return readable(it) }
        // 경로 가운데에 symbolic link나 submodule이 있으면 그 아래는 없는 것으로 나온다. 어디서 막혔는지 위에서부터 찾는다.
        path.indices.filter { path[it] == '/' }.forEach { end ->
            val parent: RepositoryEntry = snapshots.find(snapshot, path.take(end)) ?: reject("없는 경로다.")
            if (readable(parent).type == EntryType.FILE) reject("폴더가 아니라 파일이다: ${parent.path}")
        }
        reject("없는 경로다.")
    }

    private fun readable(entry: RepositoryEntry): RepositoryEntry = when (entry.type) {
        EntryType.SYMBOLIC_LINK -> reject("symbolic link는 따라가지 않는다: ${entry.path}")
        EntryType.SUBMODULE -> reject("submodule은 다른 저장소라 읽을 수 없다: ${entry.path}")
        EntryType.FILE, EntryType.DIRECTORY -> entry
    }

    // 긴 줄은 찾은 글자의 앞뒤만 남긴다.
    private fun around(line: String, text: String): String {
        if (line.length <= MAX_MATCH_LENGTH) return line
        val start: Int = (line.indexOf(text) - MATCH_CONTEXT).coerceIn(0, line.length - MAX_MATCH_LENGTH)
        return "${substring(line, start, start + MAX_MATCH_LENGTH)} (긴 줄의 일부다.)"
    }

    private fun numbered(text: String): List<String> =
        // git과 똑같이 \n으로만 줄을 센다.
        text.removeSuffix("\n").split('\n').mapIndexed { index, line -> "${index + 1}\t${shorten(line.removeSuffix("\r"))}" }

    private fun shorten(line: String): String =
        if (line.length <= MAX_LINE_LENGTH) line else "${substring(line, 0, MAX_LINE_LENGTH)} (긴 줄의 뒤를 잘랐다. 전체는 ${line.length}자다.)"

    // startLine부터 상한까지만 돌려준다. 잘렸으면 이어 읽는 방법을 붙인다.
    private fun page(lines: List<String>, startLine: Int): String {
        if (lines.isEmpty()) return "(아무것도 없다.)"
        if (startLine > lines.size) reject("전체가 ${lines.size}줄이다. start_line을 줄인다.")
        val shown: List<String> = takeWithinLength(lines.drop(startLine - 1).take(MAX_LINES))
        val lastLine: Int = startLine - 1 + shown.size
        val text: String = shown.joinToString("\n")
        return if (lastLine == lines.size) text else "$text\n(전체 ${lines.size}줄 가운데 ${lastLine}줄까지다. 이어 보려면 start_line을 ${lastLine + 1}로 해서 다시 부른다.)"
    }

    private fun takeWithinLength(lines: List<String>): List<String> {
        var length = 0
        return lines.takeWhile {
            length += it.length + 1
            length <= MAX_LENGTH
        }
    }

    // 글자 하나(surrogate pair)의 가운데를 자르지 않는다. 반쪽만 남으면 모델의 API가 요청을 거절한다.
    private fun substring(line: String, start: Int, end: Int): String =
        line.substring(start, end).let { if (it.first().isLowSurrogate()) it.drop(1) else it }.let { if (it.last().isHighSurrogate()) it.dropLast(1) else it }

    private fun arguments(call: ToolCall, vararg names: String): Arguments {
        val json: JsonNode = try {
            jsonMapper.readTree(call.arguments)
        } catch (_: JacksonException) {
            reject("인자가 올바른 JSON이 아니다.")
        }
        if (!json.isObject) reject("인자는 JSON object여야 한다.")
        if (json.propertyNames().any { it !in names }) reject("모르는 인자가 있다. 쓸 수 있는 인자는 ${names.joinToString()}이다.")
        return Arguments(json)
    }

    // 도구의 인자. 없거나 null이면 null이고, 종류가 다르면 거절한다.
    private class Arguments(private val json: JsonNode) {
        fun string(name: String): String? = value(name)?.let {
            if (!it.isString) reject("${name}에는 문자열을 넣는다.")
            if (!isWellFormed(it.stringValue())) reject("${name}에 깨진 글자가 있다.")
            it.stringValue()
        }

        fun boolean(name: String): Boolean? = value(name)?.let { if (it.isBoolean) it.booleanValue() else reject("${name}에는 true나 false를 넣는다.") }

        fun positive(name: String): Int? = value(name)?.let {
            if (it.isIntegralNumber && it.canConvertToInt() && it.intValue() > 0) it.intValue() else reject("${name}에는 1 이상의 정수를 넣는다.")
        }

        private fun value(name: String): JsonNode? = json.get(name)?.takeUnless { it.isNull }
    }

    private class ToolRejectedException(message: String) : RuntimeException(message)

    companion object {
        // 한 번에 돌려주는 줄과 글자의 상한. 한 줄의 상한보다 전체의 상한이 커서 적어도 한 줄은 나온다.
        private const val MAX_LINES = 1000
        private const val MAX_LENGTH = 30_000
        private const val MAX_LINE_LENGTH = 2000

        // 이보다 큰 파일은 메모리에 올리지 않는다.
        private const val MAX_FILE_BYTES = 1024 * 1024L

        private const val MAX_SEARCH_LENGTH = 200
        private const val MAX_MATCHES = 100
        private const val MAX_MATCH_LENGTH = 300
        private const val MATCH_CONTEXT = 50

        private fun reject(message: String): Nothing = throw ToolRejectedException(message)
    }
}
