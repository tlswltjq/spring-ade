package com.ade.domain

import com.ade.ConditionalOnWorker
import org.springframework.stereotype.Component
import tools.jackson.core.JacksonException
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper

// 모델이 제안을 내는 도구. 인자를 읽어 확인한다.
@Component
@ConditionalOnWorker
class PlanReader(
    private val snapshots: RepositorySnapshots,
    private val jsonMapper: JsonMapper,
) {
    val spec = ToolSpec(
        "submit_plan",
        "이슈를 나눈 결과를 낸다. 저장소를 충분히 읽은 뒤에 한 번만 부른다. 받아들여지면 분석이 끝난다. 틀린 곳이 있으면 이유를 돌려주므로 고쳐서 다시 낸다.",
        """
        {
          "type": "object",
          "properties": {
            "summary": {"type": "string", "description": "이슈를 어떻게 이해했고 왜 이렇게 나눴는지. 바꿀 것이 없으면 그 이유. ${MAX_SUMMARY_LENGTH}자까지다."},
            "proposals": {
              "type": "array",
              "description": "맡길 작업. 먼저 해야 하는 것부터 적는다. ${MAX_PROPOSALS}개까지다. 바꿀 것이 없으면 비운다.",
              "items": {
                "type": "object",
                "properties": {
                  "scope": {"type": "string", "description": "작업의 범위를 나타내는 짧은 이름. 영문 소문자, 숫자, -로 50자까지다. 제안마다 다르게 적는다. 이슈 전체를 작업 하나로 맡길 때만 뺀다."},
                  "instruction": {"type": "string", "description": "coding agent에 이슈의 내용과 함께 넘길 지시. 무엇을 바꾸고 무엇을 건드리지 않는지, 무엇으로 확인하는지 적는다. ${MAX_INSTRUCTION_LENGTH}자까지다."},
                  "reason": {"type": "string", "description": "이것을 작업 하나로 묶은 이유. ${MAX_REASON_LENGTH}자까지다."},
                  "evidence_files": {"type": "array", "items": {"type": "string"}, "description": "근거가 된 파일의 경로. 저장소에 있는 파일만 1개부터 ${MAX_FILES}개까지 적는다."}
                },
                "required": ["instruction", "reason", "evidence_files"],
                "additionalProperties": false
              }
            }
          },
          "required": ["summary", "proposals"],
          "additionalProperties": false
        }
        """.trimIndent(),
    )

    // 틀린 곳이 있으면 PlanRejectedException이다. 모델이 한 번에 고칠 수 있게 모두 모아 알려 준다.
    fun read(call: ToolCall, snapshot: RepositorySnapshot): Plan {
        val json: JsonNode = try {
            jsonMapper.readTree(call.arguments)
        } catch (_: JacksonException) {
            throw PlanRejectedException(listOf("인자가 올바른 JSON이 아니다."))
        }
        val problems: MutableList<String> = mutableListOf()
        val summary: String = text(json, "summary", MAX_SUMMARY_LENGTH, "", problems)
        val items: JsonNode? = json.get("proposals")
        when {
            items == null || !items.isArray -> problems += "proposals에는 배열을 넣는다."
            items.size() > MAX_PROPOSALS -> problems += "제안은 ${MAX_PROPOSALS}개까지다."
        }
        // 종류가 틀렸거나 너무 많으면 하나씩 보지 않는다.
        if (problems.isNotEmpty()) throw PlanRejectedException(problems)

        val proposals: List<Proposal> = checkNotNull(items).mapIndexed { index, item -> proposal(item, "${index + 1}번 제안: ", snapshot, problems) }
        if (proposals.size > 1 && proposals.any { it.scope == null }) problems += "제안이 둘 이상이면 모두 scope를 적는다."
        proposals.mapNotNull { it.scope }.groupBy { it }.filterValues { it.size > 1 }.keys.forEach { problems += "scope가 겹친다: $it" }
        if (problems.isNotEmpty()) throw PlanRejectedException(problems)
        return Plan(summary, proposals)
    }

    private fun proposal(json: JsonNode, prefix: String, snapshot: RepositorySnapshot, problems: MutableList<String>): Proposal {
        val scope: JsonNode? = json.get("scope")?.takeUnless { it.isNull }
        if (scope != null && !(scope.isString && TaskOrder.SCOPE.matches(scope.stringValue()))) {
            problems += "${prefix}scope는 영문 소문자, 숫자, -로 50자까지다."
        }
        val files: JsonNode? = json.get("evidence_files")
        val paths: List<String> = files?.takeIf { it.isArray }?.filter { it.isString }?.map { it.stringValue() }?.distinct().orEmpty()
        when {
            files == null || !files.isArray || files.any { !it.isString } -> problems += "${prefix}evidence_files에는 문자열의 배열을 넣는다."
            paths.size !in 1..MAX_FILES -> problems += "${prefix}evidence_files에는 파일을 1개부터 ${MAX_FILES}개까지 적는다."
            else -> paths.filterNot { snapshots.isFile(snapshot, it) }.forEach { problems += "${prefix}저장소에 없는 파일이다: ${it.take(200)}" }
        }
        return Proposal(
            scope = scope?.takeIf { it.isString }?.stringValue(),
            instruction = text(json, "instruction", MAX_INSTRUCTION_LENGTH, prefix, problems),
            reason = text(json, "reason", MAX_REASON_LENGTH, prefix, problems),
            evidenceFiles = paths,
        )
    }

    private fun text(json: JsonNode, name: String, maxLength: Int, prefix: String, problems: MutableList<String>): String {
        val text: String = json.get(name)?.takeIf { it.isString }?.stringValue()?.trim().orEmpty()
        when {
            text.isEmpty() -> problems += "$prefix${name}이 비어 있다."
            text.length > maxLength -> problems += "$prefix${name}이 너무 길다(${text.length}자). ${maxLength}자까지다."
        }
        return text
    }

    companion object {
        private const val MAX_PROPOSALS = 10
        private const val MAX_FILES = 20

        // 제안을 모두 채워도 답 한 번의 길이(IssueAnalyzer)에 들어가야 한다. 작업의 지시(TaskOrder)보다 짧다.
        private const val MAX_SUMMARY_LENGTH = 1000
        private const val MAX_INSTRUCTION_LENGTH = 1000
        private const val MAX_REASON_LENGTH = 500
    }
}

class PlanRejectedException(val problems: List<String>) : RuntimeException(problems.joinToString("\n"))
