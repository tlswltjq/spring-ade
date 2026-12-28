package com.ade.storage

import com.ade.domain.ActionKind
import com.ade.domain.AgentAction
import tools.jackson.databind.JsonNode

// CLI의 출력에 나온 도구 호출을 agent가 한 일로 바꾼다. 파일의 내용(Edit이나 Write의 본문, diff)은 읽지 않는다.
// 빠진 값은 비워 둔다. 모르는 모양 때문에 실행이 실패하면 안 된다.

// agent의 container에서 작업 공간이 있는 곳.
internal const val AGENT_WORKSPACE = "/workspace"

// Claude Code의 tool_use 하나.
internal fun claudeActionOf(use: JsonNode): AgentAction {
    val name: String? = use.string("name")
    val input: JsonNode = use.path("input")
    return when (name) {
        "Read" -> AgentAction(ActionKind.READ, input.string("file_path")?.let { inWorkspace(it) })
        "Edit", "MultiEdit" -> AgentAction(ActionKind.EDIT, input.string("file_path")?.let { inWorkspace(it) })
        "NotebookEdit" -> AgentAction(ActionKind.EDIT, input.string("notebook_path")?.let { inWorkspace(it) })
        "Write" -> AgentAction(ActionKind.WRITE, input.string("file_path")?.let { inWorkspace(it) })
        "Grep", "Glob" -> AgentAction(ActionKind.SEARCH, input.string("pattern"))
        "Bash" -> AgentAction(ActionKind.COMMAND, input.string("command"))
        else -> AgentAction(ActionKind.OTHER, name)
    }
}

// codex app-server의 item 하나. 도구를 쓴 것이 아니거나 모르는 종류면 null이다.
internal fun codexActionOf(item: JsonNode): AgentAction? = when (item.string("type")) {
    "commandExecution" -> commandActionOf(item)
    "fileChange" -> fileActionOf(item.path("changes").values().toList())
    "mcpToolCall", "dynamicToolCall" -> AgentAction(ActionKind.OTHER, item.string("tool"))
    "webSearch" -> AgentAction(ActionKind.OTHER, "webSearch")
    "imageView" -> AgentAction(ActionKind.READ, item.string("path")?.let { inWorkspace(it) })
    else -> null
}

// codex는 파일을 읽거나 찾는 것도 명령으로 하고, 무엇을 한 것인지 commandActions에 풀어 준다. 하나일 때만 그것을 쓴다.
private fun commandActionOf(item: JsonNode): AgentAction {
    val command: String? = item.string("command")?.let { withoutShell(it) }
    val action: JsonNode = item.path("commandActions").values().singleOrNull() ?: return AgentAction(ActionKind.COMMAND, command)
    return when (action.string("type")) {
        "read" -> AgentAction(ActionKind.READ, (action.string("path") ?: action.string("name"))?.let { inWorkspace(it) } ?: command)
        "search" -> AgentAction(ActionKind.SEARCH, action.string("query") ?: action.string("path")?.let { inWorkspace(it) } ?: command)
        "listFiles" -> AgentAction(ActionKind.SEARCH, action.string("path")?.let { inWorkspace(it) } ?: command)
        else -> AgentAction(ActionKind.COMMAND, action.string("command") ?: command)
    }
}

private fun fileActionOf(changes: List<JsonNode>): AgentAction {
    // 종류는 {"type":"add"}처럼 객체로 온다.
    val kind: ActionKind = if (changes.isNotEmpty() && changes.all { it.path("kind").string("type") == "add" }) ActionKind.WRITE else ActionKind.EDIT
    val first: String? = changes.firstOrNull()?.string("path")?.let { inWorkspace(it) }
    return AgentAction(kind, if (first != null && changes.size > 1) "$first 외 ${changes.size - 1}개" else first)
}

// 예: /bin/bash -lc './gradlew test' -> ./gradlew test. 풀 수 없는 모양이면 그대로 둔다.
private fun withoutShell(command: String): String {
    val script: String = SHELL.find(command)?.let { command.substring(it.range.last + 1) } ?: return command
    return when {
        script.length >= 2 && script.startsWith("'") && script.endsWith("'") -> script.substring(1, script.length - 1).replace("'\"'\"'", "'").replace("'\\''", "'")
        script.length >= 2 && script.startsWith("\"") && script.endsWith("\"") -> script.substring(1, script.length - 1).replace(ESCAPED, "$1")
        else -> script
    }
}

private fun inWorkspace(path: String): String = if (path == AGENT_WORKSPACE) "." else path.removePrefix("$AGENT_WORKSPACE/")

private fun JsonNode.string(name: String): String? = path(name).takeIf { it.isString }?.asString()

private val SHELL = Regex("^(/\\S*/)?(ba|z)?sh -l?c ")

// 큰따옴표 안에서 \를 붙여 적은 글자.
private val ESCAPED = Regex("\\\\([\"\\\\$`])")
