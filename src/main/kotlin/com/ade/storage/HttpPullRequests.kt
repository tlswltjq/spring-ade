package com.ade.storage

import com.ade.ConditionalOnWorker
import com.ade.domain.GitHubConnection
import com.ade.domain.PullRequestRejectedException
import com.ade.domain.PullRequests
import com.ade.domain.Task
import com.fasterxml.jackson.annotation.JsonProperty
import org.springframework.core.ParameterizedTypeReference
import org.springframework.http.MediaType
import org.springframework.stereotype.Component
import org.springframework.web.client.RestClient
import tools.jackson.databind.JsonNode

// GitHub REST API로 PR을 찾고 연다.
@Component
@ConditionalOnWorker
class HttpPullRequests(
    gitHubConnection: GitHubConnection,
) : PullRequests {
    private val restClient: RestClient = gitHubRestClient(gitHubConnection)

    override fun find(task: Task): String? {
        val owner: String = task.repo.substringBefore('/')
        return restClient.get()
            .uri("/repos/${task.repo}/pulls?state=all&per_page=1&head={head}", "$owner:${task.branchName}")
            .exchange { _, response -> response.read(200, object : ParameterizedTypeReference<List<PullRequestJson>>() {}) }
            .firstOrNull()?.htmlUrl
    }

    override fun open(task: Task, title: String, body: String): String = restClient.post()
        .uri("/repos/${task.repo}/pulls")
        .contentType(MediaType.APPLICATION_JSON)
        .body(NewPullRequestJson(title, head = task.branchName, base = task.baseBranch, body = body))
        .exchange { _, response ->
            if (response.statusCode.value() == 422) throw PullRequestRejectedException(reason(response.bodyTo(JsonNode::class.java)))
            response.read(201, object : ParameterizedTypeReference<PullRequestJson>() {})
        }
        .htmlUrl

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
        // GitHub는 거절한 이유를 본문에 적는다.
        check(statusCode.value() == expected) { "status=$statusCode, body=${bodyTo(String::class.java)?.take(500)}" }
        return checkNotNull(bodyTo(type)) { "응답이 비어 있다" }
    }

    private class NewPullRequestJson(val title: String, val head: String, val base: String, val body: String)

    private class PullRequestJson(@param:JsonProperty("html_url") val htmlUrl: String)
}
