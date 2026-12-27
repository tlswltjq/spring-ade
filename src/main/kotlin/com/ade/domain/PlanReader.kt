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
            "questions": {
              "type": "array",
              "description": "작업을 맡기기 전에 사람이 정해야 하는 것. ${MAX_QUESTIONS}개까지다. 없으면 비운다.",
              "items": {
                "type": "object",
                "properties": {
                  "question": {"type": "string", "description": "무엇을 정해야 하는지. ${MAX_QUESTION_LENGTH}자까지다."},
                  "options": {"type": "array", "items": {"type": "string"}, "description": "고를 수 있는 것. 2개부터 ${MAX_OPTIONS}개까지, 하나에 ${MAX_OPTION_LENGTH}자까지다. 질문 없이 읽어도 뜻이 통하게 적는다."},
                  "recommended": {"type": "integer", "description": "추천하는 선택지의 번호. 1부터 센다."},
                  "reason": {"type": "string", "description": "추천하는 이유와 다른 선택지를 고르면 달라지는 것. ${MAX_QUESTION_REASON_LENGTH}자까지다."}
                },
                "required": ["question", "options", "recommended", "reason"],
                "additionalProperties": false
              }
            },
            "proposals": {
              "type": "array",
              "description": "맡길 작업. 먼저 해야 하는 것부터 적는다. ${MAX_PROPOSALS}개까지다. 바꿀 것이 없으면 비운다.",
              "items": {
                "type": "object",
                "properties": {
                  "scope": {"type": "string", "description": "작업의 범위를 나타내는 짧은 이름. 영문 소문자, 숫자, -로 50자까지다. 제안마다 다르게 적는다. 이슈 전체를 작업 하나로 맡길 때만 뺀다."},
                  "instruction": {"type": "string", "description": "coding agent에 이슈의 내용과 함께 넘길 지시. 무엇을 바꾸고 무엇을 건드리지 않는지, 무엇으로 확인하는지 적는다. ${MAX_INSTRUCTION_LENGTH}자까지다."},
                  "reason": {"type": "string", "description": "이것을 작업 하나로 묶은 이유. ${MAX_REASON_LENGTH}자까지다."},
                  "evidence_files": {"type": "array", "items": {"type": "string"}, "description": "근거가 된 파일의 경로. 저장소에 있는 파일만 1개부터 ${MAX_FILES}개까지 적는다."},
                  "after": {"type": "integer", "description": "이 작업보다 먼저 병합되어야 하는 제안의 번호. 1부터 세고, 자기보다 앞에 적은 제안만 된다. 없으면 뺀다."}
                },
                "required": ["instruction", "reason", "evidence_files"],
                "additionalProperties": false
              }
            }
          },
          "required": ["summary", "questions", "proposals"],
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
        val asked: JsonNode? = array(json, "questions", "질문", MAX_QUESTIONS, problems)
        val items: JsonNode? = array(json, "proposals", "제안", MAX_PROPOSALS, problems)
        // 종류가 틀렸거나 너무 많으면 하나씩 보지 않는다.
        if (problems.isNotEmpty()) throw PlanRejectedException(problems)

        val questions: List<Question> = checkNotNull(asked).mapIndexed { index, item -> question(item, "${index + 1}번 질문: ", problems) }
        val proposals: List<Proposal> = checkNotNull(items).mapIndexed { index, item -> proposal(item, index + 1, snapshot, problems) }
        if (proposals.size > 1 && proposals.any { it.scope == null }) problems += "제안이 둘 이상이면 모두 scope를 적는다."
        proposals.mapNotNull { it.scope }.groupBy { it }.filterValues { it.size > 1 }.keys.forEach { problems += "scope가 겹친다: $it" }
        if (problems.isNotEmpty()) throw PlanRejectedException(problems)
        return Plan(summary, questions, proposals)
    }

    private fun array(json: JsonNode, name: String, title: String, maxSize: Int, problems: MutableList<String>): JsonNode? {
        val array: JsonNode? = json.get(name)?.takeIf { it.isArray }
        when {
            array == null -> problems += "${name}에는 배열을 넣는다."
            array.size() > maxSize -> problems += "${title}은 ${maxSize}개까지다."
        }
        return array
    }

    private fun question(json: JsonNode, prefix: String, problems: MutableList<String>): Question {
        val given: JsonNode? = json.get("options")?.takeIf { it.isArray }
        val options: List<String> = given?.filter { it.isString }?.map { AnswerText.oneLine(it.stringValue()) }.orEmpty()
        when {
            given == null || options.size != given.size() || options.any { it.isEmpty() } -> problems += "${prefix}options에는 비어 있지 않은 문자열의 배열을 넣는다."
            options.distinct().size != options.size -> problems += "${prefix}options가 겹친다."
            options.size !in 2..MAX_OPTIONS -> problems += "${prefix}options는 2개부터 ${MAX_OPTIONS}개까지다."
            options.any { it.length > MAX_OPTION_LENGTH } -> problems += "${prefix}options는 하나에 ${MAX_OPTION_LENGTH}자까지다."
        }
        val recommended: Int = json.get("recommended")?.takeIf { it.isInt }?.intValue() ?: 0
        if (recommended !in 1..options.size) problems += "${prefix}recommended에는 options에 있는 선택지의 번호를 1부터 세어 적는다."
        return Question(
            text = text(json, "question", MAX_QUESTION_LENGTH, prefix, problems),
            options = options,
            recommended = recommended,
            reason = text(json, "reason", MAX_QUESTION_REASON_LENGTH, prefix, problems),
        )
    }

    private fun proposal(json: JsonNode, number: Int, snapshot: RepositorySnapshot, problems: MutableList<String>): Proposal {
        val prefix = "${number}번 제안: "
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
        val after: JsonNode? = json.get("after")?.takeUnless { it.isNull }
        if (after != null && !(after.isInt && after.intValue() in 1..<number)) problems += "${prefix}after에는 자기보다 앞에 적은 제안의 번호만 적는다."
        return Proposal(
            scope = scope?.takeIf { it.isString }?.stringValue(),
            instruction = text(json, "instruction", MAX_INSTRUCTION_LENGTH, prefix, problems),
            reason = text(json, "reason", MAX_REASON_LENGTH, prefix, problems),
            evidenceFiles = paths,
            after = after?.takeIf { it.isInt }?.intValue(),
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
        private const val MAX_PROPOSALS = 8
        private const val MAX_FILES = 10
        private const val MAX_QUESTIONS = 3
        private const val MAX_OPTIONS = 4

        // 질문과 제안을 모두 채워도(14,100자) 파일의 경로까지 답 한 번의 길이(IssueAnalyzer의 MAX_OUTPUT_TOKENS)에 들어가야 한다. 작업의 지시(TaskOrder)보다 짧다.
        private const val MAX_SUMMARY_LENGTH = 1000
        private const val MAX_INSTRUCTION_LENGTH = 1000
        private const val MAX_REASON_LENGTH = 300
        private const val MAX_QUESTION_LENGTH = 200
        private const val MAX_OPTION_LENGTH = 100
        private const val MAX_QUESTION_REASON_LENGTH = 300
    }
}

class PlanRejectedException(val problems: List<String>) : RuntimeException(problems.joinToString("\n"))
