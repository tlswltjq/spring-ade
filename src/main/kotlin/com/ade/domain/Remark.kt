package com.ade.domain

import java.time.Instant

// 사람이 PR에 쓴 글. PR의 댓글, review를 제출하며 쓴 글, 줄에 단 댓글이다.
class Remark(
    val url: String,
    val author: IssueAuthor,
    val body: String,
    // 줄에 단 댓글은 review를 제출한 때다. 그전에는 다른 사람에게 보이지 않는다.
    val writtenAt: Instant,
    // 줄에 단 댓글에만 있다.
    val line: RemarkedLine? = null,
) {
    // 서버에 시킨 것. "/ade"로 시작한다.
    val isRequest: Boolean = REQUEST.containsMatchIn(body)

    // 시킨 말. "/ade"만 적었으면 비어 있다.
    val text: String = body.replaceFirst(REQUEST, "").trim()

    // 서버가 단 것. 서버의 token은 대개 사람의 것이라 글쓴이로는 구분하지 못한다.
    val isFromServer: Boolean = PullRequestComment.MARK in body

    companion object {
        private val REQUEST = Regex("""^\s*/ade(?=\s|$)""")
    }
}

class RemarkedLine(
    val path: String,
    // 그 뒤의 commit에서 사라진 줄이면 없다.
    val number: Int?,
    // 댓글을 단 줄까지의 변경.
    val diff: String,
)

// PR의 댓글. 호출은 storage의 구현이 한다. 테스트에서는 가짜 구현을 쓴다.
interface PullRequestComments {
    // PR에 쓴 글 모두. 아직 제출하지 않은 review는 뺀다. 쓴 차례대로다.
    fun findAll(repo: String, number: Int): List<Remark>

    // PR에 이 표시가 든 댓글이 있는지. 줄에 단 댓글은 보지 않는다.
    fun contains(repo: String, number: Int, mark: String): Boolean

    fun write(repo: String, number: Int, body: String)
}
