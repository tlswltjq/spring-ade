package com.ade.storage

import com.ade.ConditionalOnWorker
import com.ade.domain.GitHubConnection
import com.ade.domain.IssueAuthor
import com.ade.domain.IssueComments
import com.ade.domain.PostedComment
import com.ade.domain.Remark
import com.fasterxml.jackson.annotation.JsonProperty
import java.time.Instant
import org.springframework.core.ParameterizedTypeReference
import org.springframework.http.MediaType
import org.springframework.stereotype.Component
import org.springframework.web.client.RestClient

// GitHub REST API로 이슈의 댓글을 읽고 단다.
@Component
@ConditionalOnWorker
class HttpIssueComments(
    gitHubConnection: GitHubConnection,
) : IssueComments {
    private val restClient: RestClient = gitHubRestClient(gitHubConnection)

    // 저장소에 한 번만 묻는다. 이슈마다 묻지 않는다.
    override fun findSince(repo: String, since: Instant): List<PostedComment> =
        restClient.getAll("/repos/$repo/issues/comments?since=$since&sort=updated&direction=asc", LIST).map {
            val author = IssueAuthor(it.user?.login ?: "ghost", it.authorAssociation)
            // PR의 댓글도 issue_url은 이슈의 주소다. 사람이 보는 주소로 가른다.
            PostedComment(it.issueUrl.substringAfterLast('/').toInt(), "/pull/" in it.htmlUrl, Remark(it.htmlUrl, author, it.body.orEmpty(), it.createdAt), it.updatedAt)
        }

    override fun contains(repo: String, number: Int, mark: String): Boolean = restClient.getAll("/repos/$repo/issues/$number/comments", LIST).any { mark in it.body.orEmpty() }

    override fun write(repo: String, number: Int, body: String) {
        restClient.post().uri("/repos/$repo/issues/$number/comments").contentType(MediaType.APPLICATION_JSON).body(mapOf("body" to body)).exchange { _, response ->
            check(response.statusCode.value() == 201) { "status=${response.statusCode}, body=${response.bodyTo(String::class.java)?.take(500)}" }
        }
    }

    private class CommentJson(
        @param:JsonProperty("html_url") val htmlUrl: String,
        @param:JsonProperty("issue_url") val issueUrl: String,
        val body: String?,
        // 지워진 계정이면 없다.
        val user: UserJson?,
        @param:JsonProperty("author_association") val authorAssociation: String,
        @param:JsonProperty("created_at") val createdAt: Instant,
        @param:JsonProperty("updated_at") val updatedAt: Instant,
    )

    private class UserJson(val login: String)

    companion object {
        private val LIST = object : ParameterizedTypeReference<List<CommentJson>>() {}
    }
}
