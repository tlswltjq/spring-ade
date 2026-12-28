package com.ade.domain

import com.ade.ConditionalOnAppMode
import com.ade.ConditionalOnWorker
import java.io.CharArrayReader
import java.time.Instant
import org.springframework.stereotype.Component
import tools.jackson.core.JacksonException
import tools.jackson.core.JsonParser
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper

// 나누는 agent의 마지막 응답을 읽어 확인한다. 정해 둔 것에 하나라도 어긋나면 MalformedGoalPlanException이다. 짐작해서 고쳐 읽지 않는다.
// 근거로 적은 파일은 작업 공간이 아니라 시작한 commit에서 찾는다. agent가 만들어 둔 파일이나 밖을 가리키는 link를 근거로 치지 않는다.
@Component
@ConditionalOnAppMode
@ConditionalOnWorker
class GoalPlanReader(
    private val snapshots: RepositorySnapshots,
    private val jsonMapper: JsonMapper,
) {
    fun read(response: String?, terms: GoalPlanTerms, snapshot: RepositorySnapshot): GoalPlan {
        val json: JsonNode = findAnswer(response.orEmpty()) ?: reject("마지막 응답에 JSON 객체가 없습니다.")
        val outcome: GoalOutcome = GoalOutcome.entries.find { it.name == json.get("outcome")?.takeIf { value -> value.isString }?.stringValue() }
            ?: reject("outcome이 ${GoalOutcome.entries.joinToString()} 가운데 하나가 아닙니다.")
        val requirements: List<String> = readRequirements(json, terms)
        val summary: String = text(json, "summary", "", MAX_SUMMARY_LENGTH)
        val findings: List<GoalFinding> = readFindings(json, requirements.ifEmpty { terms.requirements }.size, isFirst = terms.requirements.isEmpty(), snapshot)
        val stops: List<PlannedStop> = readStops(json, terms)
        val issues: List<JsonNode> = array(json, "issues", "")
        val question: JsonNode? = json.get("question")?.takeUnless { it.isNull }
        // 말이 어긋난 답은 어느 쪽이 맞는지 알 수 없다.
        if (outcome != GoalOutcome.ISSUES && issues.isNotEmpty()) reject("outcome이 ${outcome}인데 issues가 있습니다.")
        if (outcome != GoalOutcome.QUESTION && question != null) reject("outcome이 ${outcome}인데 question이 있습니다.")
        return when (outcome) {
            GoalOutcome.DONE -> {
                requireAllMet(findings)
                terms.carried.find { it.state.isLive && it.issue.number !in stops.map { stop -> stop.issue } }?.let { reject("outcome이 DONE인데 이어 가는 이슈 ${it.issue.number}번이 stop에 없습니다.") }
                GoalPlan.Done(requirements, summary, findings, stops)
            }
            GoalOutcome.ISSUES -> {
                if (findings.isNotEmpty() && findings.all { it.isMet }) reject("요구 사항을 모두 채웠다고 했는데 issues가 있습니다.")
                GoalPlan.Issues(requirements, summary, findings, stops, readIssues(issues, terms, isOptional = terms.carried.size > stops.size))
            }
            GoalOutcome.QUESTION -> GoalPlan.Ask(requirements, summary, findings, stops, readQuestion(question ?: reject("outcome이 QUESTION인데 question이 없습니다.")))
        }
    }

    // 앞뒤에 다른 글이나 code block의 표시가 있어도 되도록, 온전한 객체 가운데 마지막 것을 찾는다. 안에 든 객체는 따로 세지 않는다. "{}"는 코드를 옮긴 글로 본다.
    private fun findAnswer(response: String): JsonNode? {
        val characters: CharArray = response.toCharArray()
        var found: JsonNode? = null
        var start: Int = response.indexOf('{')
        while (start >= 0) {
            val end: Int? = try {
                // 객체가 끝나는 곳까지만 읽는다. 뒤에 무엇이 있는지는 상관없다.
                jsonMapper.createParser(CharArrayReader(characters, start, characters.size - start)).use { parser: JsonParser ->
                    val json: JsonNode = parser.readValueAsTree()
                    if (!json.isEmpty) found = json
                    start + parser.currentLocation().charOffset.toInt()
                }
            } catch (_: JacksonException) {
                null
            }
            start = response.indexOf('{', end ?: (start + 1))
        }
        return found
    }

    // 정해 둔 것이 있으면 그대로 따른다. 바꿀 수 있게 하면 채우지 못한 것을 빼고 끝났다고 할 수 있다.
    private fun readRequirements(json: JsonNode, terms: GoalPlanTerms): List<String> {
        if (!terms.canWriteRequirements) return emptyList()
        val items: List<JsonNode> = array(json, "requirements", "")
        if (items.isEmpty() && terms.mustWriteRequirements) reject("사람이 지시를 바꿨으므로 requirements를 모두 다시 적어야 합니다.")
        if (items.isEmpty() && terms.requirements.isNotEmpty()) return emptyList()
        if (items.size !in 1..MAX_REQUIREMENTS) reject("requirements는 1개부터 ${MAX_REQUIREMENTS}개까지입니다.")
        return items.mapIndexed { index, item -> text(item, "requirements의 ${index + 1}번", MAX_REQUIREMENT_LENGTH) }
    }

    // 요구 사항마다 하나씩 모두 답해야 한다. 요구 사항을 처음 적는 바퀴에는 빼도 된다. 번호의 순서로 돌려준다.
    private fun readFindings(json: JsonNode, requirements: Int, isFirst: Boolean, snapshot: RepositorySnapshot): List<GoalFinding> {
        val items: List<JsonNode> = array(json, "findings", "")
        if (isFirst && items.isEmpty()) return emptyList()
        val findings: List<GoalFinding> = items.mapIndexed { index, item ->
            val prefix = "findings의 ${index + 1}번 "
            GoalFinding(
                requirement = item.get("requirement")?.takeIf { it.isInt }?.intValue() ?: reject("${prefix}requirement가 숫자가 아닙니다."),
                isMet = item.get("met")?.takeIf { it.isBoolean }?.booleanValue() ?: reject("${prefix}met이 true나 false가 아닙니다."),
                // 없는 곳을 적은 것은 저장하지 않는다. 화면에서 근거로 보인다.
                evidence = array(item, "evidence", prefix).take(MAX_EVIDENCE).mapIndexed { number, value -> text(value, "${prefix}evidence의 ${number + 1}번", MAX_EVIDENCE_LENGTH) }.filter { snapshots.findEvidence(snapshot, it) != null },
            )
        }
        if (findings.map { it.requirement }.sorted() != (1..requirements).toList()) reject("findings에는 요구 사항 ${requirements}개마다 하나씩 적어야 합니다.")
        return findings.sortedBy { it.requirement }
    }

    private fun requireAllMet(findings: List<GoalFinding>) {
        if (findings.isEmpty()) reject("outcome이 DONE인데 findings가 없습니다.")
        findings.find { !it.isMet }?.let { reject("outcome이 DONE인데 ${it.requirement}번 요구 사항을 채우지 못했다고 했습니다.") }
        findings.find { it.evidence.isEmpty() }?.let { reject("${it.requirement}번 요구 사항을 채웠다는 근거에 저장소에 있는 파일이 없습니다.") }
    }

    private fun readStops(json: JsonNode, terms: GoalPlanTerms): List<PlannedStop> {
        val stops: List<PlannedStop> = array(json, "stop", "").mapIndexed { index, item ->
            val prefix = "stop의 ${index + 1}번 "
            val number: Int = item.get("issue")?.takeIf { it.isInt }?.intValue() ?: reject("${prefix}issue가 숫자가 아닙니다.")
            if (terms.carried.none { it.issue.number == number }) reject("${prefix}issue($number)가 이어 가는 이슈의 번호가 아닙니다.")
            PlannedStop(number, text(item, "reason", prefix, MAX_REASON_LENGTH))
        }
        val numbers: List<Int> = stops.map { it.issue }
        if (numbers.distinct().size != numbers.size) reject("stop에 같은 이슈가 두 번 있습니다.")
        // 앞의 것이 병합되어야 시작하는 이슈는 앞의 것을 그만두면 끝내 시작하지 못한다.
        val gone: List<Int> = numbers.filter { number -> terms.carried.any { it.issue.number == number && it.state != GoalIssueState.DONE } }
        terms.carried.filter { it.pullRequest == null && it.state.isLive && it.issue.number !in numbers }.forEach { waiting ->
            waiting.issue.after.find { it in gone }?.let { reject("${it}번 이슈를 그만두면 그것을 기다리는 ${waiting.issue.number}번도 stop에 있어야 합니다.") }
        }
        return stops
    }

    // 더 만들 수 있는 이슈가 하나도 없으면 답이 틀린 것이 아니다. 사람에게 더 할지 묻는다(GoalPlanRecorder). isOptional이면 이어 가는 이슈만으로 되어 새로 만들지 않아도 된다.
    private fun readIssues(items: List<JsonNode>, terms: GoalPlanTerms, isOptional: Boolean): List<PlannedIssue> {
        if (items.isEmpty() && isOptional) return emptyList()
        val max: Int = if (terms.issuesLeft == 0) GoalPlanTerms.MAX_ISSUES else terms.maxIssues
        if (items.size !in 1..max) reject("issues는 1개부터 ${max}개까지인데 ${items.size}개입니다.")
        return items.mapIndexed { index, item ->
            val number: Int = index + 1
            val prefix = "issues의 ${number}번 "
            val title: String = text(item, "title", prefix, MAX_TITLE_LENGTH)
            if (title.any { it.isISOControl() || it == '\u2028' || it == '\u2029' }) reject("${prefix}title은 한 줄이어야 합니다.")
            // 하나면 배열로 묶지 않고 번호만 적어도 된다.
            val after: List<JsonNode> = item.get("after")?.takeUnless { it.isNull }?.let { if (it.isArray) it.toList() else listOf(it) }.orEmpty()
            if (after.any { !(it.isInt && it.intValue() in 1..<number) }) reject("${prefix}after에는 자기보다 앞에 적은 이슈의 번호만 적습니다.")
            val conditions: List<String> = array(item, "doneWhen", prefix).mapIndexed { at, value -> text(value, "${prefix}doneWhen의 ${at + 1}번", MAX_REQUIREMENT_LENGTH) }
            if (conditions.size !in 1..MAX_CONDITIONS) reject("${prefix}doneWhen에는 끝났는지 가릴 조건을 1개부터 ${MAX_CONDITIONS}개까지 적습니다.")
            PlannedIssue(title, "${text(item, "body", prefix, MAX_BODY_LENGTH)}\n\n## 완료 조건\n\n${conditions.joinToString("\n") { "- ${it.replace("\n", "\n  ")}" }}", after.map { it.intValue() }.distinct())
        }
    }

    private fun readQuestion(json: JsonNode): Question {
        val prefix = "question의 "
        val options: List<String> = array(json, "options", prefix).mapIndexed { index, item -> text(item, "${prefix}options의 ${index + 1}번", MAX_OPTION_LENGTH) }
        if (options.size !in 2..MAX_OPTIONS || options.distinct().size != options.size) reject("${prefix}options에는 서로 다른 것을 2개부터 ${MAX_OPTIONS}개까지 적습니다.")
        val recommended: Int = json.get("recommended")?.takeIf { it.isInt }?.intValue() ?: 0
        if (recommended !in 1..options.size) reject("${prefix}recommended가 options에 있는 번호가 아닙니다.")
        return Question(text(json, "text", prefix, MAX_QUESTION_LENGTH), options, recommended, text(json, "reason", prefix, MAX_REASON_LENGTH))
    }

    // 없거나 null이면 빈 것과 같다.
    private fun array(json: JsonNode, name: String, prefix: String): List<JsonNode> {
        val value: JsonNode = json.get(name)?.takeUnless { it.isNull } ?: return emptyList()
        if (!value.isArray) reject("$prefix${name}가 배열이 아닙니다.")
        return value.toList()
    }

    private fun text(json: JsonNode, name: String, prefix: String, maxLength: Int): String = text(json.get(name), "$prefix$name", maxLength)

    private fun text(value: JsonNode?, name: String, maxLength: Int): String {
        val text: String = value?.takeIf { it.isString }?.stringValue()?.trim().orEmpty()
        if (text.isEmpty()) reject("${name}에 글이 없습니다.")
        if (text.length > maxLength) reject("${name}이 너무 깁니다(${text.length}자). ${maxLength}자까지입니다.")
        // DB에 넣을 수 없다.
        if ('\u0000' in text || !isWellFormed(text)) reject("${name}에 쓸 수 없는 글자가 있습니다.")
        return text
    }

    private fun reject(reason: String): Nothing = throw MalformedGoalPlanException(reason)

    companion object {
        const val MAX_CONDITIONS = 5
        const val MAX_REQUIREMENTS = 20
        const val MAX_OPTIONS = 4
        const val MAX_SUMMARY_LENGTH = 3000
        const val MAX_REQUIREMENT_LENGTH = 500
        const val MAX_EVIDENCE_LENGTH = 500

        // table의 column에 맞춘다.
        const val MAX_TITLE_LENGTH = 200
        const val MAX_BODY_LENGTH = 10_000
        const val MAX_QUESTION_LENGTH = 500
        const val MAX_OPTION_LENGTH = 200
        const val MAX_REASON_LENGTH = 1000

        // 하나씩 git으로 찾는다. 뒤의 것은 버린다.
        private const val MAX_EVIDENCE = 10
    }
}

class MalformedGoalPlanException(val reason: String) : RuntimeException(reason)

// 나누는 agent의 답이 지켜야 할 것. 시키는 글(GoalPlanPromptWriter)과 답을 읽는 것이 같은 값을 쓴다.
class GoalPlanTerms(
    // 정해 둔 요구 사항. 아직 없으면 비어 있다.
    val requirements: List<String>,
    // 요구 사항을 적거나 다시 적어도 되는지.
    val canWriteRequirements: Boolean,
    // 이 Goal에서 더 만들 수 있는 이슈의 수.
    val issuesLeft: Int,
    // 요구 사항을 꼭 다시 적어야 하는지. 사람이 지시를 바꿨는데 앞의 것을 그대로 두면, 바뀐 지시를 하지 않고도 끝났다고 할 수 있다.
    val mustWriteRequirements: Boolean = false,
    // 앞의 바퀴에서 이어 온 이슈. 끝난 것도 들어 있을 수 있다.
    val carried: List<GoalIssueProgress> = emptyList(),
) {
    val maxIssues: Int get() = minOf(issuesLeft, MAX_ISSUES)

    companion object {
        // 한 바퀴에 나눌 수 있는 이슈의 수.
        const val MAX_ISSUES = 8

        // progress는 그 Goal의 이슈 모두다(GoalProgressReader).
        fun of(goal: Goal, rounds: List<GoalRound>, progress: List<GoalIssueProgress>, answers: List<GoalAnswer>, instructions: List<GoalInstruction>, startedAt: Instant): GoalPlanTerms {
            val terms: GoalPlanTerms = of(goal, rounds, progress.map { it.issue }, answers, startedAt)
            val isRevised: Boolean = instructions.any { it.isPending && !it.createdAt.isAfter(startedAt) }
            return GoalPlanTerms(goal.requirements, terms.canWriteRequirements || isRevised, terms.issuesLeft, mustWriteRequirements = isRevised, carried = carriedOf(goal, progress))
        }

        // 지시가 바뀌거나 물은 뒤에 앞의 바퀴에서 이어 온 이슈.
        private fun carriedOf(goal: Goal, progress: List<GoalIssueProgress>): List<GoalIssueProgress> = progress.filter { it.issue.status == GoalIssueStatus.OPEN && it.issue.round < goal.round }

        // startedAt은 agent를 실행한 시도가 시작한 때다. 그 뒤에 온 답은 agent가 보지 못했으므로 다음에 센다.
        fun of(goal: Goal, rounds: List<GoalRound>, issues: List<GoalIssue>, answers: List<GoalAnswer>, startedAt: Instant): GoalPlanTerms {
            // 마지막으로 나눈 바퀴를 시작한 뒤에 사람이 답했으면 시킨 일이 달라졌을 수 있다.
            val lastPlanned: Instant? = rounds.filter { it.outcome != null }.maxOfOrNull { it.createdAt }
            // 금액이나 횟수를 늘리라는 답으로는 바꾸지 못한다. 채우지 못한 것을 빼고 끝났다고 할 수 있다.
            val isAnswered: Boolean = answers.any { answer -> answer.answer != null && !GoalObstacle.isOnlyMore(answer.answer) && answer.answeredAt?.let { !it.isAfter(startedAt) && (lastPlanned == null || it.isAfter(lastPlanned)) } == true }
            return GoalPlanTerms(goal.requirements, goal.requirements.isEmpty() || isAnswered, maxOf(goal.limits.issues - issues.size, 0))
        }
    }
}
