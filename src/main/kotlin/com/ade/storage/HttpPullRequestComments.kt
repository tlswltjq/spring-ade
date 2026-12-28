package com.ade.storage

import com.ade.ConditionalOnWorker
import com.ade.domain.IssueAuthor
import com.ade.domain.PullRequestComments
import com.ade.domain.Remark
import com.ade.domain.RemarkedLine
import com.ade.domain.RepositoryRef
import com.fasterxml.jackson.annotation.JsonProperty
import java.time.Instant
import org.springframework.core.ParameterizedTypeReference
import org.springframework.stereotype.Component
import org.springframework.web.client.RestClient

// GitHub REST API로 PR의 댓글과 review를 읽는다. GitHub는 PR의 댓글을 이슈의 댓글로 다룬다.
@Component
@ConditionalOnWorker
class HttpPullRequestComments(
    private val gitHub: GitHubApi,
) : PullRequestComments {

    // agent를 준비하면서도 읽는다. 잠깐 끊긴 것이면 실패로 치지 않고 기다렸다가 다시 하게 한다(OutageWaiter).
    override fun findAll(repository: RepositoryRef, number: Int): List<Remark> = callGitHub { read(repository, number) }

    private fun read(repository: RepositoryRef, number: Int): List<Remark> {
        val rest: RestClient = gitHub.open(repository).rest
        // review를 먼저 읽는다. 그사이 제출한 review의 줄 댓글은 짝이 없어 빠지고, 다음에 함께 읽는다.
        val reviews: List<ReviewJson> = rest.getAll("/pulls/$number/reviews", object : ParameterizedTypeReference<List<ReviewJson>>() {}).filter { it.submittedAt != null }
        val submittedAt: Map<Long, Instant?> = reviews.associate { it.id to it.submittedAt }
        val lines: List<Remark> = rest.getAll("/pulls/$number/comments", object : ParameterizedTypeReference<List<LineCommentJson>>() {}).mapNotNull {
            val writtenAt: Instant = (if (it.reviewId == null) it.createdAt else submittedAt[it.reviewId]) ?: return@mapNotNull null
            Remark(it.htmlUrl, author(it.user, it.authorAssociation), it.body.orEmpty(), writtenAt, RemarkedLine(it.path, it.line, it.diffHunk))
        }
        return (reviews.filter { !it.body.isNullOrBlank() }.map { Remark(it.htmlUrl, author(it.user, it.authorAssociation), it.body.orEmpty(), checkNotNull(it.submittedAt)) } +
            lines +
            comments(rest, number).map { Remark(it.htmlUrl, author(it.user, it.authorAssociation), it.body.orEmpty(), it.createdAt) }).sortedBy { it.writtenAt }
    }

    private fun comments(rest: RestClient, number: Int): List<CommentJson> = rest.getAll("/issues/$number/comments", object : ParameterizedTypeReference<List<CommentJson>>() {})

    // 지워진 계정이면 user가 없다.
    private fun author(user: UserJson?, association: String): IssueAuthor = IssueAuthor(user?.login ?: "ghost", association, user?.id)

    private class CommentJson(
        @param:JsonProperty("html_url") val htmlUrl: String,
        val body: String?,
        val user: UserJson?,
        @param:JsonProperty("author_association") val authorAssociation: String,
        @param:JsonProperty("created_at") val createdAt: Instant,
    )

    private class ReviewJson(
        val id: Long,
        @param:JsonProperty("html_url") val htmlUrl: String,
        val body: String?,
        val user: UserJson?,
        @param:JsonProperty("author_association") val authorAssociation: String,
        // 아직 제출하지 않았으면 없다. token의 주인에게는 쓰는 중인 것도 보인다.
        @param:JsonProperty("submitted_at") val submittedAt: Instant?,
    )

    private class LineCommentJson(
        @param:JsonProperty("html_url") val htmlUrl: String,
        val body: String?,
        val user: UserJson?,
        @param:JsonProperty("author_association") val authorAssociation: String,
        @param:JsonProperty("created_at") val createdAt: Instant,
        @param:JsonProperty("pull_request_review_id") val reviewId: Long?,
        val path: String,
        val line: Int?,
        @param:JsonProperty("diff_hunk") val diffHunk: String,
    )

    private class UserJson(val login: String, val id: Long? = null)
}
