package com.ade.domain

import com.ade.ConditionalOnAppMode
import java.math.BigDecimal
import java.math.RoundingMode
import java.time.Duration
import org.springframework.stereotype.Component

// Goal과 나눈 이슈를 GitHub에 만들 때의 제목과 본문을 쓴다. 지시와 agent의 글은 사람을 부르거나, 다른 이슈를 닫거나, 서버의 표시로 읽히지 않게 고친다.
@Component
@ConditionalOnAppMode
class GoalIssueWriter(
    private val pullRequestWriter: PullRequestWriter,
) {
    fun title(goal: Goal): String = cut(neutralize(goal.title), MAX_TITLE_LENGTH)

    fun title(issue: GoalIssue): String = cut(neutralize(issue.title.replace(BLANKS, " ")), MAX_TITLE_LENGTH)

    fun body(goal: Goal): String = listOf(
        "${markOf(goal)}\nADE가 이 지시를 여러 이슈로 나누고, 이슈마다 PR을 생성해 진행합니다. 생성한 이슈에는 이 이슈의 번호가 적혀 있어, 이슈가 생성될 때마다 아래에 표시됩니다.",
        "## 지시",
        closeFence(neutralize(goal.instruction)),
        "---",
        "지시는 서버에 별도로 저장되므로 이 본문을 수정해도 작업에 반영되지 않습니다. 결정이 필요한 사항은 이 이슈에 댓글로 질문하며, 답변도 여기에서 받습니다. 지시를 변경하려면 `/ade `로 시작하는 댓글을 작성하고, 중단하려면 `/ade 중지`라고 작성해 주세요. 운영자의 댓글만 처리합니다.",
    ).joinToString("\n\n")

    // 표시를 맨 앞에 둔다. "/ade"로 시작하는 글도 되지 않는다.
    fun body(issue: GoalIssue, goalNumber: Int): String = listOf(
        "${markOf(issue)}\n${closeFence(neutralize(issue.body))}",
        "목표: #$goalNumber",
        "---",
        "ADE가 생성한 이슈입니다. 작업 내용은 서버에 별도로 저장되므로 이 본문을 수정해도 반영되지 않습니다. 변경하거나 추가할 내용은 댓글로 작성해 주세요. 운영자의 댓글만 처리합니다.",
    ).joinToString("\n\n")

    // 끝난 Goal의 이슈에 다는 댓글. isRunning이면 아직 도는 작업이 있어 비용은 쓸 수 있는 만큼 센 것이다. remark는 확인하지 못한 것처럼 사람이 알아야 할 말이고, mentions는 GitHub가 알려 줄 사람의 이름이다. 없는 것은 적지 않는다.
    // agent가 쓴 요구 사항은 맨 뒤에 둔다.
    fun finished(goal: Goal, pullRequests: List<GoalPullRequest>, spentUsd: BigDecimal, isRunning: Boolean, remark: String?, mentions: List<String>): String {
        val (byServer: List<GoalPullRequest>, byPerson: List<GoalPullRequest>) = pullRequests.filter { it.isMerged }.partition { it.isMergedByServer }
        val merged: List<GoalPullRequest> = byServer + byPerson
        val whoMerged: String = listOfNotNull("ADE가 ${byServer.size}개".takeIf { byServer.isNotEmpty() }, "직접 병합 ${byPerson.size}개".takeIf { byPerson.isNotEmpty() }).joinToString(", ")
        val cost: BigDecimal = spentUsd.setScale(2, RoundingMode.HALF_UP)
        return listOfNotNull(
            "${pullRequestWriter.mention(mentions)}**목표를 완료했습니다.**${remark?.let { " $it" }.orEmpty()}",
            listOfNotNull(
                "- 병합한 PR: ${numbersOf(merged)} ($whoMerged)".takeIf { merged.isNotEmpty() },
                pullRequests.filter { it.isMerging }.ifEmpty { null }?.let { "- 병합 중인 PR: ${numbersOf(it)}" },
                pullRequests.filter { it.isOpen }.ifEmpty { null }?.let { "- 아직 열려 있는 PR: ${numbersOf(it)}" },
                pullRequests.filter { it.isClosed }.ifEmpty { null }?.let { "- 병합하지 않고 닫은 PR: ${numbersOf(it)}" },
                goal.endedAt?.let { "- 걸린 시간: ${describe(Duration.between(goal.createdAt, it))}" },
                "- 예상 비용: ${if (isRunning) "최대 " else ""}약 ${cost}달러 (추정)".takeIf { cost.signum() > 0 },
            ).joinToString("\n"),
            goal.requirements.ifEmpty { null }?.joinToString("\n", prefix = "에이전트가 모두 충족했다고 판단한 요구 사항:\n\n") { "- ${inOneLine(it)}" },
        ).joinToString("\n\n")
    }

    // 도중에 더한 지시를 받았다고 Goal의 이슈에 다는 댓글. 화면에서 더한 것도 여기에 남긴다.
    fun revised(instruction: String, by: String): String =
        "**새로운 지시를 추가했습니다**(${codeOf(by)}). 코드를 다시 확인해 진행 중인 작업을 계속할지 결정합니다. 그때까지 새 작업을 시작하거나 PR을 병합하지 않습니다.\n\n${closeFence(neutralize(instruction))}"

    // 하지 않기로 한 이슈의 PR에 다는 댓글. reason은 나누는 agent가 적은 것이다.
    fun withdrawn(issue: GoalIssue): String =
        "목표의 지시가 변경되어 이 작업을 중단하고 PR을 닫습니다. 브랜치는 삭제하지 않으므로 필요하면 PR을 다시 열 수 있습니다.\n\n이유: ${inOneLine(issue.reason ?: "기록된 이유가 없습니다.")}"

    private fun codeOf(name: String): String = "`${name.replace("`", "")}`"

    // code의 표시를 떼면 "`<h1>`"이 태그가 되어 사라지거나 뒤의 글을 바꾼다. 모두 글자로 보이게 한다.
    // 등록한 이슈(FiledIssueWriter)에도 쓴다. 아래의 둘도 같다.
    fun inOneLine(text: String): String = pullRequestWriter.inOneLine(text.visibleText()).replace("<", "&lt;").replace("~~~", "~$ZERO_WIDTH_SPACE~~")

    private fun numbersOf(pullRequests: List<GoalPullRequest>): String = pullRequests.map { it.number }.sorted().joinToString(", ") { "#$it" }

    // 큰 단위 둘까지만 적는다. 예: 3시간 20분, 2일 5시간
    private fun describe(duration: Duration): String =
        listOf("${duration.toDays()}일", "${duration.toHoursPart()}시간", "${duration.toMinutesPart()}분")
            .dropWhile { it.startsWith("0") }.take(2).filterNot { it.startsWith("0") }.joinToString(" ").ifEmpty { "1분 미만" }

    // 화면에 보이지 않는다. 이미 만들었는지 이것으로 찾는다.
    fun markOf(goal: Goal): String = markOf(goal.id.value)

    fun markOf(issue: GoalIssue): String = markOf(issue.id)

    private fun markOf(id: String): String = "${Reply.MARK}$id -->"

    // 보이지 않는 글은 agent에도 넘기지 않으므로(Issue.trustedText) 뺀다. 빼고 나서 이어져 새로 생긴 주석은 글자로 보이게 한다. 닫지 않은 주석은 뒤의 글을 모두 숨긴다.
    fun neutralize(text: String): String = pullRequestWriter.quote(text.visibleText().trim()).replace("<!--", "<$ZERO_WIDTH_SPACE!--")

    // 닫지 않은 code block을 닫는다. 그대로 두면 뒤에 적은 Goal의 번호까지 code가 되어 이어지지 않는다.
    fun closeFence(text: String): String {
        var open: String? = null
        text.lineSequence().mapNotNull { FENCE.find(it) }.forEach {
            val (fence: String, rest: String) = it.destructured
            val before: String? = open
            open = when {
                // 여는 줄에 backtick이 더 있으면 code block이 아니다.
                before == null -> fence.takeUnless { fence.startsWith("`") && "`" in rest }
                fence.first() == before.first() && fence.length >= before.length && rest.isBlank() -> null
                else -> before
            }
        }
        return open?.let { "$text\n$it" } ?: text
    }

    companion object {
        // GitHub는 제목을 256자까지, 본문을 65536자까지 받는다. 본문은 quote가 50000자로 자른다.
        private const val MAX_TITLE_LENGTH = 256
        private const val ZERO_WIDTH_SPACE = '\u200B'
        private val FENCE = Regex("^ {0,3}(`{3,}|~{3,})(.*)$")
    }
}

// Goal의 이름. 지시의 첫 줄이다. GitHub의 이슈의 제목으로도 쓴다.
val Goal.title: String
    get() {
        val line: String = instruction.visibleText().lineSequence().firstOrNull { it.isNotBlank() }.orEmpty().replace(BLANKS, " ").trim()
        return if (line.length <= MAX_NAME_LENGTH) line.ifEmpty { "목표" } else cut(line, MAX_NAME_LENGTH) + "…"
    }

// 글자 하나(surrogate pair)의 가운데를 자르지 않는다. 반쪽이 남으면 GitHub가 요청을 거절한다.
private fun cut(text: String, length: Int): String = if (text.length <= length) text else text.take(length).dropLastWhile { it.isHighSurrogate() }

private const val MAX_NAME_LENGTH = 100
private val BLANKS = Regex("\\s+")
