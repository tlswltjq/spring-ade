package com.ade.storage

import com.ade.ConditionalOnWorker
import com.ade.domain.PullRequestRejectedException
import com.ade.domain.PullRequestSnapshot
import com.ade.domain.PullRequestState
import com.ade.domain.PullRequests
import com.ade.domain.RepositoryRef
import com.ade.domain.Task
import com.fasterxml.jackson.annotation.JsonProperty
import java.time.Instant
import org.springframework.core.ParameterizedTypeReference
import org.springframework.http.MediaType
import org.springframework.stereotype.Component
import org.springframework.web.client.RestClient
import tools.jackson.databind.JsonNode

// GitHub REST API로 PR을 찾고, 열고, 읽는다.
@Component
@ConditionalOnWorker
class HttpPullRequests(
    private val gitHubApi: GitHubApi,
) : PullRequests {

    override fun find(task: Task): String? {
        val gitHub: RepositoryApi = gitHubApi.open(task.repository)
        val owner: String = gitHub.name.substringBefore('/')
        val found: List<PullRequestJson> = callGitHub {
            gitHub.rest.get().uri("/pulls?state=all&per_page=1&head={head}", "$owner:${task.branchName}")
                .exchange { _, response -> response.read(200, object : ParameterizedTypeReference<List<PullRequestJson>>() {}) }
        }
        return found.firstOrNull()?.htmlUrl
    }

    override fun open(task: Task, title: String, body: String): String = gitHubApi.open(task.repository).rest.post()
        .uri("/pulls")
        .contentType(MediaType.APPLICATION_JSON)
        .body(NewPullRequestJson(title, head = task.branchName, base = task.baseBranch, body = body))
        .exchange { _, response ->
            if (response.statusCode.value() == 422) throw PullRequestRejectedException(reason(response.bodyTo(JsonNode::class.java)))
            response.read(201, object : ParameterizedTypeReference<PullRequestJson>() {})
        }
        .htmlUrl

    override fun read(repository: RepositoryRef, number: Int): PullRequestSnapshot {
        val found: PullRequestDetailJson = callGitHub {
            gitHubApi.open(repository).rest.get().uri("/pulls/$number")
                .exchange { _, response -> response.read(200, object : ParameterizedTypeReference<PullRequestDetailJson>() {}) }
        }
        val state: PullRequestState = when {
            found.mergedAt != null -> PullRequestState.MERGED
            found.closedAt != null -> PullRequestState.CLOSED
            else -> PullRequestState.OPEN
        }
        return PullRequestSnapshot(state, found.head.sha, found.createdAt, found.mergedAt ?: found.closedAt, found.updatedAt, conflicted = found.mergeable?.not())
    }

    // GitHub는 PR 하나에 commit을 250개까지만 보여 준다.
    override fun countPersonCommits(repository: RepositoryRef, number: Int): Int {
        val rest: RestClient = gitHubApi.open(repository).rest
        val commits: MutableList<CommitJson> = mutableListOf()
        do {
            val page: List<CommitJson> = rest.get().uri("/pulls/$number/commits?per_page=$PAGE_SIZE&page=${commits.size / PAGE_SIZE + 1}")
                .exchange { _, response -> response.read(200, object : ParameterizedTypeReference<List<CommitJson>>() {}) }
            commits += page
        } while (page.size == PAGE_SIZE)
        return commits.count { it.parents.size < 2 && it.commit.author?.email != SERVER_EMAIL }
    }

    // 예: {"message":"Validation Failed","errors":[{"message":"No commits between main and ade/task-…"}]}
    // 값이 잘못됐으면 message 없이 {"field":"base","code":"invalid"}처럼 온다.
    private fun reason(error: JsonNode?): String {
        fun text(node: JsonNode, name: String): String = node.path(name).asString("")
        val details: List<String> = error?.path("errors")?.values().orEmpty()
            .map { text(it, "message").ifBlank { "${text(it, "field")} ${text(it, "code")}".trim() } }
            .filter { it.isNotBlank() }
        return details.ifEmpty { listOf(error?.path("message")?.asString("").orEmpty()) }.joinToString(", ").take(300)
    }

    private fun <T : Any> RestClient.RequestHeadersSpec.ConvertibleClientHttpResponse.read(expected: Int, type: ParameterizedTypeReference<T>): T {
        if (statusCode.value() != expected) throw failure()
        return checkNotNull(bodyTo(type)) { "응답이 비어 있다" }
    }

    private class NewPullRequestJson(val title: String, val head: String, val base: String, val body: String)

    private class PullRequestJson(@param:JsonProperty("html_url") val htmlUrl: String)

    private class PullRequestDetailJson(
        val head: HeadJson,
        @param:JsonProperty("created_at") val createdAt: Instant,
        @param:JsonProperty("updated_at") val updatedAt: Instant,
        @param:JsonProperty("merged_at") val mergedAt: Instant?,
        @param:JsonProperty("closed_at") val closedAt: Instant?,
        // 아직 계산하지 않았으면 null이다. 이렇게 읽으면 GitHub가 계산을 시작한다.
        val mergeable: Boolean?,
    )

    private class HeadJson(val sha: String)

    private class CommitJson(val commit: CommitDetailJson, val parents: List<HeadJson>)

    private class CommitDetailJson(val author: AuthorJson?)

    private class AuthorJson(val email: String?)

    companion object {
        private const val PAGE_SIZE = 100
    }
}
