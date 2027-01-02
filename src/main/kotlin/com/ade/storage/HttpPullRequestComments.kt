package com.ade.storage

import com.ade.ConditionalOnWorker
import com.ade.domain.IssueAuthor
import com.ade.domain.PullRequestComments
import com.ade.domain.PullRequestTalk
import com.ade.domain.Remark
import com.ade.domain.RemarkedLine
import com.ade.domain.RepositoryRef
import com.ade.domain.ReviewState
import com.ade.domain.SubmittedReview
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
    override fun read(repository: RepositoryRef, number: Int): PullRequestTalk = callGitHub { readTalk(repository, number) }

    private fun readTalk(repository: RepositoryRef, number: Int): PullRequestTalk {
        val rest: RestClient = gitHub.open(repository).rest
        // review를 먼저 읽는다. 그사이 제출한 review의 줄 댓글은 짝이 없어 빠지고, 다음에 함께 읽는다.
        val reviews: Map<Long, Remark> = rest.getAll("/pulls/$number/reviews", object : ParameterizedTypeReference<List<ReviewJson>>() {}).filter { it.submittedAt != null }.associate { it.id to toRemark(it) }
        val lines: List<Remark> = rest.getAll("/pulls/$number/comments", object : ParameterizedTypeReference<List<LineCommentJson>>() {}).mapNotNull {
            val review: Remark? = it.reviewId?.let { id -> reviews[id] ?: return@mapNotNull null }
            Remark(it.htmlUrl, author(it.user, it.authorAssociation), it.body.orEmpty(), review?.writtenAt ?: it.createdAt, RemarkedLine(it.path, it.line, it.diffHunk), review?.review)
        }
        val comments: List<Remark> = comments(rest, number).map { Remark(it.htmlUrl, author(it.user, it.authorAssociation), it.body.orEmpty(), it.createdAt) }
        return PullRequestTalk(
            remarks = (reviews.values.filter { it.body.isNotBlank() } + lines + comments).sortedBy { it.writtenAt },
            reviews = reviews.values.filter { it.verdict != null }.sortedBy { it.writtenAt },
        )
    }

    private fun toRemark(json: ReviewJson) =
        Remark(json.htmlUrl, author(json.user, json.authorAssociation), json.body.orEmpty(), checkNotNull(json.submittedAt), review = SubmittedReview(stateOf(json.state), json.commitId, json.id))

    // 모르는 상태는 결정으로 보지 않는다.
    private fun stateOf(state: String): ReviewState = ReviewState.entries.find { it.name == state } ?: ReviewState.COMMENTED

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
        val state: String,
        @param:JsonProperty("commit_id") val commitId: String?,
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
