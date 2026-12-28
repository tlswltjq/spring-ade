package com.ade.domain

import java.time.Duration
import java.time.Instant
import java.util.UUID

// 서버가 이슈나 PR에 다는 댓글.
class Reply(
    // "cmt_" + 16진수 32자.
    val id: String,
    val repository: RepositoryRef,
    // 이슈나 PR의 번호. GitHub는 둘에 번호를 이어 매긴다.
    val number: Int,
    val body: String,
    val createdAt: Instant,
    // 아직 달지 않았으면 null이다.
    val sentAt: Instant? = null,
) {
    // 화면에 보이지 않는다. 이미 단 댓글인지 이것으로 찾는다.
    val mark: String = "$MARK$id -->"

    // 글 앞에 둔다. agent의 글에 닫지 않은 code block이 있어도 가려지고, "/ade"로 시작하는 글이 되지도 않는다.
    val markedBody: String = "$mark\n$body"

    // GitHub에서 읽은 글이 이 댓글 그대로인지. GitHub는 줄바꿈을 바꾸거나 끝의 빈칸을 뺄 수 있다.
    fun matches(body: String): Boolean = normalize(body) == normalize(markedBody)

    fun isGivenUp(now: Instant): Boolean = sentAt == null && !createdAt.isAfter(now.minus(GIVE_UP_AFTER))

    private fun normalize(text: String): String = text.replace("\r\n", "\n").trim()

    companion object {
        fun of(repository: RepositoryRef, number: Int, body: String, now: Instant) = Reply("cmt_${UUID.randomUUID().toString().replace("-", "")}", repository, number, body, now)

        // 같은 까닭으로 한 번만 달 댓글. key가 같으면 id도 같다.
        fun once(key: String, repository: RepositoryRef, number: Int, body: String, now: Instant) = Reply(idFor(key), repository, number, body, now)

        fun idFor(key: String): String = "cmt_${UUID.nameUUIDFromBytes(key.toByteArray()).toString().replace("-", "")}"

        // 이만큼 지나도록 달지 못한 것은 그만둔다(ReplySender).
        val GIVE_UP_AFTER: Duration = Duration.ofDays(1)

        const val MARK = "<!-- ade:"

        // 서버가 단 댓글의 id. 아니면 null이다. 표시는 누구나 베낄 수 있으므로, 이것만으로 서버의 글이라고 믿지 않는다.
        fun idOf(body: String): String? = MARKED.find(body)?.groupValues?.get(1)

        private val MARKED = Regex("^$MARK(cmt_[0-9a-f]{32}) -->")
    }
}
