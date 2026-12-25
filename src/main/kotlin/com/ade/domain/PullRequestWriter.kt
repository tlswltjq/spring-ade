package com.ade.domain

import org.springframework.stereotype.Component

// PR의 제목과 본문을 쓴다. 본문은 저장된 시도에서 만들어, 서버를 다시 켠 뒤에도 같은 내용을 쓸 수 있다.
@Component
class PullRequestWriter {
    // commit 메시지로도 쓴다.
    fun title(task: Task): String = "이슈 #${task.issueNumber} 작업" + task.scope?.let { " ($it)" }.orEmpty()

    // PR을 고친 commit의 메시지. 왜 이렇게 고쳤는지 PR에서 볼 수 있게 agent의 응답을 넣는다.
    fun fixMessage(history: TaskHistory, fix: TaskFix): String {
        val response: String = quote(history.attempts.last().finalResponse)
        val subject: String = when (fix.cause) {
            is FixCause.CiFailure -> "CI 실패를 고친다"
            is FixCause.ReviewRequest -> "댓글로 시킨 것을 고친다"
        }
        return "$subject (이슈 #${history.task.issueNumber})\n\n" + response.take(MAX_COMMIT_RESPONSE_LENGTH).dropLastWhile { it.isHighSurrogate() }
    }

    // 고치기가 끝난 뒤 PR에 다는 댓글.
    fun fixReport(fix: TaskFix, result: FixResult, response: String?): String {
        val changed: String = if (result == FixResult.PUSHED) "고쳐서 commit을 하나 더했다" else "보았고, 파일은 고치지 않았다"
        return "${describe(fix)} $changed.\n\n${quote(response)}"
    }

    fun fixFailure(fix: TaskFix, reason: String?): String =
        "${describe(fix)} 고치지 못했다. PR은 그대로다. 다시 시키려면 `/ade`로 시작하는 댓글을 단다.\n\n${fenced(reason ?: "이유를 알 수 없다")}"

    fun fixCancellation(fix: TaskFix): String = "${describe(fix)} 취소했다. PR은 그대로다. 다시 시키려면 `/ade`로 시작하는 댓글을 단다."

    // 이슈의 댓글로 맡긴 일에 답하는 댓글.
    fun taskAccepted(task: Task): String = "맡았다. 끝나면 여기에 답한다. (작업 `${task.id.value}`)"

    fun taskRefused(commentUrl: String, reason: String): String = "[댓글]($commentUrl)로 시킨 것을 맡지 못했다. $reason"

    // response는 agent의 마지막 응답이다. 바꿀 것이 없었으면 왜 그런지가 거기에 있다.
    fun taskReport(task: Task, response: String?): String = when (task.status) {
        TaskStatus.PR_OPENED -> "PR을 열었다. ${task.prUrl}"
        TaskStatus.NO_CHANGES -> "보았고, 바꿀 것이 없었다.\n\n${quote(response)}"
        TaskStatus.CANCELED -> "작업을 취소했다. 다시 시키려면 `/ade`로 시작하는 댓글을 새로 쓴다."
        TaskStatus.FAILED -> "끝내지 못했다. 다시 시키려면 `/ade`로 시작하는 댓글을 새로 쓴다.\n\n${fenced(task.failureReason ?: "이유를 알 수 없다")}"
        TaskStatus.QUEUED, TaskStatus.RUNNING, TaskStatus.PUSHED -> error("끝나지 않은 작업입니다: ${task.id.value}")
    }

    private fun describe(fix: TaskFix): String = when (val cause: FixCause = fix.cause) {
        is FixCause.CiFailure -> "CI 실패(${cause.jobs.replace("`", "")})를"
        is FixCause.ReviewRequest -> "[댓글](${cause.url})로 시킨 것을"
    }

    fun body(history: TaskHistory): String {
        val task: Task = history.task
        val attempt: AttemptRecord = history.attempts.last()
        return buildString {
            append("이슈 #${task.issueNumber}")
            if (task.scope != null) append("의 `${task.scope}` 범위")
            appendLine("를 맡은 작업이다. 이 PR을 병합해도 이슈는 닫히지 않는다.\n")

            appendLine("## 검증\n")
            if (attempt.checks.isEmpty()) {
                appendLine("서버가 실행한 검증이 없다. 바뀐 폴더에 맞는 검증 명령이 설정에 없다.\n")
            } else {
                appendLine("서버가 실행해 모두 통과했다.\n")
                attempt.checks.forEach { appendLine("- `${it.directory}`에서 `${it.command}`") }
                appendLine()
            }

            appendLine("## 실행\n")
            appendLine("- 작업: `${task.id.value}`")
            appendLine("- agent: ${attempt.agentName}${attempt.agentVersion?.let { " 버전 $it" }.orEmpty()} (`${attempt.model}`)")
            appendUsage(attempt.usage)
            appendLine()

            // agent가 쓴 글은 맨 뒤에 둔다. 닫지 않은 code block이 있어도 위의 내용이 깨지지 않는다.
            appendLine("## agent의 마지막 응답\n")
            append(quote(attempt.finalResponse))
        }
    }

    private fun StringBuilder.appendUsage(usage: AgentUsage?) {
        if (usage == null) {
            appendLine("- token: 읽지 못했다")
            return
        }
        usage.models.forEach {
            appendLine("- token(`${it.model}`): 입력 ${it.inputTokens}, 출력 ${it.outputTokens}, cache 읽기 ${it.cacheReadTokens}, cache 쓰기 ${it.cacheWriteTokens}")
        }
        if (!usage.complete) appendLine("- 일부 값이 빠져 실제 token은 더 많을 수 있다")
    }

    private fun quote(response: String?): String {
        if (response.isNullOrBlank()) return "(없음)"
        val safe: String = MENTION_OR_CODE.replace(removeClosingKeywords(allowCi(response))) { if (it.value == "@") "@$ZERO_WIDTH_SPACE" else it.value }
        // 글자 하나(surrogate pair)의 가운데를 자르지 않는다. 반쪽이 남으면 GitHub가 요청을 거절한다.
        return if (safe.length <= MAX_RESPONSE_LENGTH) safe else safe.take(MAX_RESPONSE_LENGTH).dropLastWhile { it.isHighSurrogate() } + "\n\n(길어서 뒤를 잘랐다)"
    }

    // commit 메시지에 있으면 GitHub가 CI를 돌리지 않는 표시를 풀어 둔다. PR 본문도 병합할 때 commit 메시지가 될 수 있다.
    private fun allowCi(text: String): String = SKIP_CI.replace(text) { "${it.value.first()}$ZERO_WIDTH_SPACE${it.value.drop(1)}" }

    // 단어를 지우면 그 앞의 단어가 새로 이슈 번호 앞에 올 수 있다. 예: "fix: closes #12". 더 지울 것이 없을 때까지 한다.
    private tailrec fun removeClosingKeywords(text: String): String {
        val removed: String = CLOSING_KEYWORD.replace(text, "")
        return if (removed == text) text else removeClosingKeywords(removed)
    }

    companion object {
        // PR 본문은 65536자까지다.
        private const val MAX_RESPONSE_LENGTH = 50_000
        private const val MAX_COMMIT_RESPONSE_LENGTH = 5_000

        // "@Service"처럼 쓴 글이 같은 이름의 GitHub 사용자에게 알림을 보내지 않게 끼워 넣는다.
        private const val ZERO_WIDTH_SPACE = '\u200B'

        private val SKIP_CI = Regex("""\[(?:skip ci|ci skip|no ci|skip actions|actions skip)]|skip-checks:\s*true""", RegexOption.IGNORE_CASE)

        // 이슈 번호 앞에서 이슈를 닫는 단어. 예: "Fixes #12", "closes: owner/name#12", "**Resolved** https://github.com/owner/name/issues/12"
        // code 안에 있어도 지운다. GitHub가 code로 보는 곳을 정확히 가려내기 어렵고, 지워도 잃는 것이 없다.
        private val CLOSING_KEYWORD = Regex(
            """(?<![A-Za-z0-9])(?:(?<mark>\*\*|__|\*|_)KEYWORD:?\k<mark>:?|KEYWORD:?)\s*"""
                .replace("KEYWORD", "(?:close[sd]?|fix(?:e[sd])?|resolve[sd]?)") +
                """(?=[*_\[(<]*(?:(?:[\w.-]+/[\w.-]+)?#|GH-|https?://github\.com/[\w.-]+/[\w.-]+/issues/)\d)""",
            RegexOption.IGNORE_CASE,
        )

        // code는 GitHub도 사용자를 부르지 않고 글자 그대로 두므로 먼저 찾아 건너뛴다. 여는 줄에 backtick이 더 있으면 code block이 아니다.
        private val MENTION_OR_CODE = Regex(
            """^ {0,3}```[^`\n]*$[\s\S]*?(?:^ {0,3}```|\z)|`[^`\n]+`|(?<![A-Za-z0-9])@(?=[A-Za-z0-9])""",
            RegexOption.MULTILINE,
        )
    }
}
