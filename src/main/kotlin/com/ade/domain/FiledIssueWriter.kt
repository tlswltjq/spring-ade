package com.ade.domain

import com.ade.ConditionalOnAppMode
import org.springframework.stereotype.Component

// 등록할 이슈의 글을 다듬고, GitHub에 올릴 제목과 본문을 쓴다.
@Component
@ConditionalOnAppMode
class FiledIssueWriter(
    private val goalIssueWriter: GoalIssueWriter,
    private val serverSecrets: ServerSecrets,
) {
    // 보이지 않는 글과 비밀 값을 뺀다. 이슈는 누구나 볼 수 있을 수 있고, 등록한 뒤에는 지워도 기록이 남는다. 남는 글이 없으면 null이다.
    fun draft(title: String, body: String, evidence: List<String> = emptyList()): IssueDraft? {
        val cleanTitle: String = cleanLine(title)
        val cleanBody: String = clean(body)
        if (cleanTitle.isEmpty() || cleanBody.isEmpty()) return null
        return IssueDraft(cut(cleanTitle, IssueDraft.MAX_TITLE_LENGTH), cut(cleanBody, IssueDraft.MAX_BODY_LENGTH), evidence.map { cut(cleanLine(it), MAX_EVIDENCE_LENGTH) }.filter { it.isNotEmpty() }.distinct().take(IssueDraft.MAX_EVIDENCE))
    }

    // 사람이나 agent의 글이 사용자를 부르거나 다른 이슈를 닫지 않게 한다.
    fun title(issue: FiledIssue): String = goalIssueWriter.neutralize(issue.draft.title).take(MAX_GITHUB_TITLE_LENGTH).dropLastWhile { it.isHighSurrogate() }

    // 표시를 맨 앞에 둔다. "/ade"로 시작하는 글도 되지 않는다. pullRequest는 발견한 작업이 연 PR의 번호다. 아직 열지 않았으면 없다.
    fun body(issue: FiledIssue, pullRequest: Int?): String {
        // 태그를 글자로 바꾸면 GitHub의 상한을 넘을 수 있다. 바꾼 뒤에 자르면 code의 끝이 잘려 나가므로, 원래의 글을 줄여 다시 바꾼다.
        val shown: String = generateSequence(IssueDraft.MAX_BODY_LENGTH) { it / 2 }.map { show(cut(issue.draft.body, it), issue.origin) }.first { it.length <= MAX_GITHUB_BODY_LENGTH }
        return listOfNotNull(
            "${markOf(issue)}\n${goalIssueWriter.closeFence(shown)}",
            issue.draft.evidence.ifEmpty { null }?.joinToString("\n", prefix = "## 근거\n\n") { "- ${goalIssueWriter.inOneLine(it).showingInvisibleEntities()}" },
            "---",
            "${sourceOf(issue.source, pullRequest)} 작업 내용은 서버에 별도로 저장되므로 이 본문을 수정해도 ADE의 작업에 반영되지 않습니다. 변경하거나 추가할 내용은 댓글로 작성해 주세요. 운영자의 댓글만 처리합니다.",
        ).joinToString("\n\n")
    }

    private fun show(text: String, origin: IssueOrigin): String {
        val neutral: String = goalIssueWriter.neutralize(text).showingInvisibleEntities()
        // 사람이 쓴 글의 태그(예: 붙여 넣은 이미지)는 그대로 둔다.
        return if (origin == IssueOrigin.WORK) neutral.showingHiddenMarkup() else neutral
    }

    // 화면에 보이지 않는다. 이미 만들었는지 이것으로 찾는다.
    fun markOf(issue: FiledIssue): String = "${Reply.MARK}${issue.id} -->"

    private fun sourceOf(source: IssueSource, pullRequest: Int?): String = when (source) {
        is IssueSource.Screen -> "ADE 화면에서 등록한 이슈입니다(`${source.login.replace("`", "")}`)."
        // 외부 PR의 리뷰면 number가 그 PR이다.
        is IssueSource.Work -> when (pullRequest) {
            null -> "ADE가 #${source.number} 작업 중에 발견해 등록한 이슈입니다."
            source.number -> "ADE가 PR #$pullRequest 리뷰 중에 발견해 등록한 이슈입니다."
            else -> "ADE가 #${source.number} 작업(PR #$pullRequest) 중에 발견해 등록한 이슈입니다."
        }
    }

    // 보이지 않는 글자나 주석을 사이에 끼워 나눈 비밀 값도 찾게, 빼고 나서 가린다.
    private fun clean(text: String): String = serverSecrets.mask(text.withoutInvisibleCharacters().visibleText()).trim()

    private fun cleanLine(text: String): String = clean(text).replace(BLANKS, " ").trim()

    // 비밀 값을 가린 뒤에 자른다. 먼저 자르면 잘린 비밀 값을 알아보지 못한다. 글자 하나(surrogate pair)의 가운데는 자르지 않는다.
    private fun cut(text: String, limit: Int): String = if (text.length <= limit) text else text.take(limit - 1).dropLastWhile { it.isHighSurrogate() } + "…"

    companion object {
        private const val MAX_EVIDENCE_LENGTH = 500

        // GitHub는 제목을 256자까지 받는다. 이름을 부르지 않게 넣은 글자 때문에 길어질 수 있다.
        private const val MAX_GITHUB_TITLE_LENGTH = 256

        // GitHub는 본문을 65536자까지 받는다. 태그를 글자로 바꾸면 길어진다. 근거와 안내를 적을 자리를 남긴다.
        private const val MAX_GITHUB_BODY_LENGTH = 40_000
        private val BLANKS = Regex("\\s+")
    }
}
