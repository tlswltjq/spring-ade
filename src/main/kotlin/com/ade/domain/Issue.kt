package com.ade.domain

import java.time.Instant

// GitHub 이슈와 그 댓글.
class Issue(
    val number: Int,
    val title: String,
    val body: String,
    val author: IssueAuthor,
    val comments: List<IssueComment>,
    // 서버가 만든 이슈다(Goal과 그것을 나눈 것, 등록한 FiledIssue). 제목과 본문은 GitHub가 아니라 서버에 적어 둔 것이다.
    val isCreatedByServer: Boolean = false,
    // 이슈가 아니라 PR이다. GitHub는 PR도 이슈의 번호로 읽게 해 준다.
    val isPullRequest: Boolean = false,
) {
    // agent와 모델에 보여 줄 글. 화면에 보이지 않는 글은 뺀다. 저장소에 권한이 없는 사람의 댓글은 뺀다. 이슈를 쓴 사람(author)은 부르는 쪽이 먼저 확인한다.
    fun trustedText(): String = buildString {
        appendLine("제목: ${title.withoutInvisibleCharacters().replace('\n', ' ')}\n")
        val text: String = if (author.isApproved) body.withoutInvisibleCharacters().trim('\n') else body.visibleText().trim()
        when {
            text.isBlank() -> appendLine("(본문 없음)\n")
            // Markdown이 아니어서 그대로 보여 준다(IssueText).
            author.isApproved -> appendLine("본문(표와 링크 같은 서식은 빠져 있다):\n\n${fenced(text)}\n")
            else -> appendLine("$text\n")
        }
        comments.filter { it.author.trusted }.forEach {
            val kind: String = when {
                Reply.MARK in it.body -> "서버가 단 답"
                Remark.isRequest(it.body) -> "서버에 시킨 말"
                else -> "댓글"
            }
            appendLine("--- $kind: ${it.author.login}, ${it.createdAt}\n")
            appendLine("${it.body.visibleText().trim()}\n")
        }
    }
}

class IssueComment(
    val body: String,
    val author: IssueAuthor,
    val createdAt: Instant,
)

class IssueAuthor(
    val login: String,
    // GitHub의 author_association. 저장소와 글쓴이의 관계다.
    val association: String,
    // GitHub의 숫자 id. 이름은 바뀌고 남이 다시 쓸 수 있다. 지워진 계정이면 없다.
    val id: Long? = null,
    // 서버가 단 답이거나 서버가 만든 이슈다. GitHub App으로 쓰면 글쓴이가 bot이라 관계로는 알 수 없다.
    val isServer: Boolean = false,
    // 저장소에 쓸 수 있는 사람이 `ade` 라벨로 승인한 글이다. 제목과 본문은 승인할 때의 것이다.
    val isApproved: Boolean = false,
) {
    // 공개 저장소에는 누구나 글을 쓸 수 있다. 저장소에 권한이 있는 사람과 서버의 글, 그런 사람이 승인한 이슈만 agent에 넘긴다.
    val trusted: Boolean = isServer || isApproved || association in TRUSTED

    // App이 등록했다. GitHub에서 사람은 이런 이름을 쓸 수 없다.
    val isBot: Boolean = isServer || login.endsWith("[bot]")

    companion object {
        private val TRUSTED: Set<String> = setOf("OWNER", "MEMBER", "COLLABORATOR")
    }
}

// GitHub 이슈를 읽는다. 구현은 storage에 둔다.
interface IssueReader {
    // 이슈가 없거나 읽을 권한이 없으면 null이다. GitHub에 닿지 않는 것처럼 확인하지 못했으면 TaskPreparationException이다.
    // 댓글은 쓴 차례대로다. 이슈를 쓴 사람이 저장소에 권한이 없으면 댓글은 읽지 않는다.
    // 서버가 만든 이슈(isCreatedByServer)면 제목과 본문은 서버에 적어 둔 것이고, 댓글은 시킬 수 있는 사람(RequestPolicy)과 서버의 것만 있다. 사람이 읽지 않고 병합하는 일이라, 저장소의 다른 구성원이 고쳐 다른 일을 시키지 못하게 한다.
    // task는 이 이슈를 맡은 작업이다. `ade` 라벨로 승인받은 글이 있으면 제목과 본문을 그것으로 읽는다. 다른 작업이 승인받은 글은 쓰지 않는다.
    fun find(repository: RepositoryRef, number: Int, task: TaskId? = null): Issue?
}
