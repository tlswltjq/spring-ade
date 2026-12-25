package com.ade.storage

import com.ade.ConditionalOnWorker
import com.ade.domain.GitHubConnection
import com.ade.domain.IssueAuthor
import com.ade.domain.PullRequestComments
import com.ade.domain.Remark
import com.ade.domain.RemarkedLine
import com.fasterxml.jackson.annotation.JsonProperty
import java.time.Instant
import org.springframework.core.ParameterizedTypeReference
import org.springframework.stereotype.Component
import org.springframework.web.client.RestClient

// GitHub REST API로 PR의 댓글과 review를 읽는다. GitHub는 PR의 댓글을 이슈의 댓글로 다룬다.
@Component
@ConditionalOnWorker
class HttpPullRequestComments(
    gitHubConnection: GitHubConnection,
) : PullRequestComments {
    private val restClient: RestClient = gitHubRestClient(gitHubConnection)

    override fun findAll(repo: String, number: Int): List<Remark> {
        // review를 먼저 읽는다. 그사이 제출한 review의 줄 댓글은 짝이 없어 빠지고, 다음에 함께 읽는다.
        val reviews: List<ReviewJson> = restClient.getAll("/repos/$repo/pulls/$number/reviews", object : ParameterizedTypeReference<List<ReviewJson>>() {}).filter { it.submittedAt != null }
        val submittedAt: Map<Long, Instant?> = reviews.associate { it.id to it.submittedAt }
        val lines: List<Remark> = restClient.getAll("/repos/$repo/pulls/$number/comments", object : ParameterizedTypeReference<List<LineCommentJson>>() {}).mapNotNull {
            val writtenAt: Instant = (if (it.reviewId == null) it.createdAt else submittedAt[it.reviewId]) ?: return@mapNotNull null
            Remark(it.htmlUrl, author(it.user, it.authorAssociation), it.body.orEmpty(), writtenAt, RemarkedLine(it.path, it.line, it.diffHunk))
        }
        return (reviews.filter { !it.body.isNullOrBlank() }.map { Remark(it.htmlUrl, author(it.user, it.authorAssociation), it.body.orEmpty(), checkNotNull(it.submittedAt)) } +
            lines +
            comments(repo, number).map { Remark(it.htmlUrl, author(it.user, it.authorAssociation), it.body.orEmpty(), it.createdAt) }).sortedBy { it.writtenAt }
    }

    private fun comments(repo: String, number: Int): List<CommentJson> = restClient.getAll("/repos/$repo/issues/$number/comments", object : ParameterizedTypeReference<List<CommentJson>>() {})

    // 지워진 계정이면 user가 없다.
    private fun author(user: UserJson?, association: String): IssueAuthor = IssueAuthor(user?.login ?: "ghost", association)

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

    private class UserJson(val login: String)
}
