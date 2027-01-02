package com.ade.domain

import java.time.Instant

// 사람이 이슈나 PR에 쓴 글. 댓글, review를 제출하며 쓴 글, 줄에 단 댓글이다.
class Remark(
    val url: String,
    val author: IssueAuthor,
    val body: String,
    // 줄에 단 댓글은 review를 제출한 때다. 그전에는 다른 사람에게 보이지 않는다.
    val writtenAt: Instant,
    // 줄에 단 댓글에만 있다.
    val line: RemarkedLine? = null,
    // GitHub의 리뷰를 제출하며 쓴 글과, 그 리뷰에서 줄에 단 댓글에만 있다.
    val review: SubmittedReview? = null,
) {
    // 서버에 시킨 것. "/ade"로 시작한다.
    val isRequest: Boolean = isRequest(body)

    // 그 주소의 댓글인지. 저장소의 이름을 바꾸면 주소가 달라져 댓글의 번호만 견준다.
    fun isAt(address: String?): Boolean = address != null && url.substringAfterLast('#') == address.substringAfterLast('#')

    // 시킨 말. "/ade"만 적었으면 비어 있다. 화면에 보이지 않는 글은 뺀다. 아무나 쓴 글까지 해석하지 않게, 볼 때 만든다.
    val text: String by lazy { body.visibleText().replaceFirst(REQUEST, "").trim() }

    // 이미 맡긴 일과 겹쳐도 따로 맡기는 것. 첫 줄이 "/ade 별도 작업"뿐이다. 지시는 다음 줄부터 적는다. 이슈의 댓글에서만 쓴다.
    val requestsSeparately: Boolean = SEPARATE_REQUEST.matches(body.trimStart().lineSequence().first())

    // 따로 맡긴다는 말을 뺀 것.
    private val order: String by lazy { if (requestsSeparately) text.substringAfter('\n', "").trim() else text }

    private val priorOrder: PriorOrder by lazy { PriorOrder.of(order) }

    // 먼저 끝나야 할 이슈나 PR의 번호. 시킨 말이 "#12 뒤에"나 "#12, #13 뒤에"로 시작하면 있다. 이슈의 댓글에서만 쓴다.
    val priorNumbers: Set<Int> get() = priorOrder.numbers

    // 순서를 적으려던 것 같은데 읽지 못했다. 모르고 바로 시작하지 않게 한다.
    val hasUnreadOrder: Boolean get() = priorOrder.hasUnread

    // 시킨 말에서 순서를 뺀 것.
    val instruction: String get() = priorOrder.rest

    // 작업이 아니라 이슈의 분석을 시킨 것. 첫 줄이 "/ade 분석"뿐이다. "/ade 분석 화면을 고친다"처럼 말이 이어지면 작업이다.
    val requestsAnalysis: Boolean = ANALYSIS_REQUEST.matches(body.trimStart().lineSequence().first())

    // 이슈를 작업 하나가 아니라 목표로 시작하게 한 것. 첫 줄이 "/ade 목표"뿐이다. "목표로 시작해 줘"나 끝의 마침표도 된다. "/ade 목표 화면을 고친다"처럼 말이 이어지면 작업이다. 이슈의 댓글에서만 쓴다.
    val requestsGoal: Boolean by lazy { GOAL_REQUEST.matches(body.trimStart().lineSequence().first()) }

    // 목표로 시작하게 하면서 다음 줄부터 덧붙인 말. email로 답해 뒤에 붙은 글은 뺀다.
    val goalAddition: String by lazy { if (requestsGoal) QuotedMail.remove(text).substringAfter('\n', "").trim() else "" }

    // 이미 본 글인지 가리는 값. 주소에서 저장소의 이름을 뺀 것이다. 이름이 바뀌면 주소도 바뀐다.
    val key: String = keyOf(url)

    // 그때나 그전에 쓴 것인지. 때가 없으면 아니다.
    fun isBefore(time: Instant?): Boolean = time != null && !writtenAt.isAfter(time)

    // Approve나 Request changes로 결정한 리뷰 자체. 그 리뷰에서 줄에 단 댓글은 아니다. 취소했으면 DISMISSED다.
    val verdict: ReviewState? = review?.state?.takeIf { line == null && it != ReviewState.COMMENTED }

    // 서버가 단 것. 서버의 token은 대개 사람의 것이라 글쓴이로는 구분하지 못한다.
    val isFromServer: Boolean = Reply.MARK in body

    companion object {
        private val REQUEST = Regex("""^\s*/ade(?=\s|$)""")
        private val ANALYSIS_REQUEST = Regex("""/ade\s+분석\s*""")
        // 빈칸을 두 곳에서 나누어 읽지 않게 한다. 나누면 빈칸이 길게 이어진 댓글에서 글자 수의 제곱만큼 걸린다.
        private val GOAL_REQUEST = Regex("""/ade\s+목표(?:로)?(?:\s*시작)?(?:\s*해(?:\s*(?:줘|주세요))?)?[\s\u00A0.!:~]*""")
        private val SEPARATE_REQUEST = Regex("""/ade\s+별도\s+작업\s*""")

        // 예: "pull/12#discussion_r345". table issue_request의 comment_key와 같아야 한다.
        fun keyOf(url: String): String = url.split('/').takeLast(2).joinToString("/")

        fun isRequest(body: String): Boolean = REQUEST.containsMatchIn(body)
    }
}

// GitHub에서 제출한 리뷰.
class SubmittedReview(
    val state: ReviewState,
    // 리뷰한 commit. 지워졌으면 없다.
    val commit: String?,
    val id: Long? = null,
)

enum class ReviewState {
    APPROVED,
    CHANGES_REQUESTED,

    // 의견만 남겼다. 결정으로 보지 않는다.
    COMMENTED,

    // Approve나 Request changes를 나중에 취소했다. 어느 쪽이었는지는 GitHub가 알려 주지 않는다.
    DISMISSED,
}

class RemarkedLine(
    val path: String,
    // 그 뒤의 commit에서 사라진 줄이면 없다.
    val number: Int?,
    // 댓글을 단 줄까지의 변경.
    val diff: String,
)

// PR에서 오간 것.
class PullRequestTalk(
    // PR에 쓴 글 모두. 쓴 차례대로다.
    val remarks: List<Remark>,
    // Approve나 Request changes로 결정한 리뷰와, 그것을 취소한 것. 제출한 차례대로다. 글 없이 제출한 것도 있다. 글이 있으면 remarks에도 있다.
    val reviews: List<Remark> = emptyList(),
) {
    // 사람마다 지금 유효한 결정. GitHub처럼 마지막 것만 친다. 의견만 남긴 리뷰는 앞의 결정을 바꾸지 않는다.
    val verdicts: List<Remark> = reviews.groupBy { it.author.login.lowercase() }.map { it.value.last() }.sortedBy { it.writtenAt }
}

// PR에 쓴 글과 리뷰. 호출은 storage의 구현이 한다. 테스트에서는 가짜 구현을 쓴다.
interface PullRequestComments {
    // 아직 제출하지 않은 review는 뺀다.
    fun read(repository: RepositoryRef, number: Int): PullRequestTalk

    fun findAll(repository: RepositoryRef, number: Int): List<Remark> = read(repository, number).remarks
}
