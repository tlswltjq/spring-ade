package com.ade.domain

import java.time.Instant
import java.util.UUID

// 서버가 이슈나 PR에 다는 댓글.
class Reply(
    // "cmt_" + 16진수 32자.
    val id: String,
    // GitHub의 "owner/name".
    val repo: String,
    // 이슈나 PR의 번호. GitHub는 둘에 번호를 이어 매긴다.
    val number: Int,
    val body: String,
    val createdAt: Instant,
) {
    // 화면에 보이지 않는다. 이미 단 댓글인지 이것으로 찾는다.
    val mark: String = "$MARK$id -->"

    // 글 앞에 둔다. agent의 글에 닫지 않은 code block이 있어도 가려지고, "/ade"로 시작하는 글이 되지도 않는다.
    val markedBody: String = "$mark\n$body"

    companion object {
        fun of(repo: String, number: Int, body: String, now: Instant) = Reply("cmt_${UUID.randomUUID().toString().replace("-", "")}", repo, number, body, now)

        const val MARK = "<!-- ade:"
        val MARK_LINE = Regex("^<!-- ade:.*-->")
    }
}
