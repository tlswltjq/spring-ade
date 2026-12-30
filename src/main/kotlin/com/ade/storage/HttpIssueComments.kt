package com.ade.storage

import com.ade.ConditionalOnWorker
import com.ade.domain.IssueAuthor
import com.ade.domain.IssueComments
import com.ade.domain.PostedComment
import com.ade.domain.Remark
import com.ade.domain.RepositoryRef
import com.fasterxml.jackson.annotation.JsonProperty
import java.net.URI
import java.time.Instant
import org.springframework.core.ParameterizedTypeReference
import org.springframework.http.MediaType
import org.springframework.stereotype.Component
import org.springframework.web.client.RestClient

// GitHub REST API로 이슈의 댓글을 읽고 단다.
@Component
@ConditionalOnWorker
class HttpIssueComments(
    private val gitHub: GitHubApi,
) : IssueComments {

    // 저장소에 한 번만 묻는다. 이슈마다 묻지 않는다.
    // 읽는 사이에 누가 앞의 댓글을 고치거나 지우면 뒤의 것이 한 칸씩 당겨져, 쪽 번호로 이어 읽으면 하나를 놓친다. 마지막으로 읽은 때부터 이어 읽는다.
    override fun findSince(repository: RepositoryRef, since: Instant): List<PostedComment> {
        val rest: RestClient = gitHub.open(repository).rest
        val found: MutableMap<String, CommentJson> = linkedMapOf()
        var from: Instant = since
        var number = 1
        do {
            val page: List<CommentJson> = rest.getPage("/issues/comments?since=$from&sort=updated&direction=asc&", number, LIST)
            // 그사이 고쳤으면 새것을 뒤에 둔다.
            page.forEach {
                found.remove(it.htmlUrl)
                found[it.htmlUrl] = it
            }
            val last: Instant? = page.lastOrNull()?.updatedAt
            // 한 쪽이 모두 같은 때의 것이면 쪽 번호로 넘어간다.
            if (last != null && last.isAfter(from)) {
                from = last
                number = 1
            } else {
                number++
            }
        } while (page.size == PAGE_SIZE)
        return found.values.map(::toPosted)
    }

    override fun findOn(repository: RepositoryRef, number: Int): List<PostedComment> =
        callGitHub { gitHub.open(repository).rest.getAll("/issues/$number/comments", LIST) }.map(::toPosted)

    private fun toPosted(json: CommentJson): PostedComment {
        val author = IssueAuthor(json.user?.login ?: "ghost", json.authorAssociation, json.user?.id)
        return PostedComment(json.issueUrl.substringAfterLast('/').toInt(), json.isPullRequest, Remark(json.htmlUrl, author, json.body.orEmpty(), json.createdAt), json.updatedAt)
    }

    override fun currentTime(repository: RepositoryRef): Instant = callGitHub {
        gitHub.open(repository).rest.get().uri("").exchange { _, response ->
            if (response.statusCode.value() != 200) throw response.failure()
            Instant.ofEpochMilli(response.headers.date).also { check(it.isAfter(Instant.EPOCH)) { "응답에 시각이 없다" } }
        }
    }

    override fun contains(repository: RepositoryRef, number: Int, mark: String): Boolean = gitHub.open(repository).rest.getAll("/issues/$number/comments", LIST).any { mark in it.body.orEmpty() }

    override fun write(repository: RepositoryRef, number: Int, body: String) {
        gitHub.open(repository).rest.post().uri("/issues/$number/comments").contentType(MediaType.APPLICATION_JSON).body(mapOf("body" to body)).exchange { _, response ->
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
    ) {
        // PR의 댓글도 issue_url은 이슈의 주소다. 사람이 보는 주소로 가른다. 저장소의 이름도 pull일 수 있어 그 다음 자리를 본다. 예: "/owner/name/pull/4"
        val isPullRequest: Boolean get() = URI(htmlUrl).path.split('/')[3] == "pull"
    }

    private class UserJson(val login: String, val id: Long? = null)

    companion object {
        private val LIST = object : ParameterizedTypeReference<List<CommentJson>>() {}
    }
}
