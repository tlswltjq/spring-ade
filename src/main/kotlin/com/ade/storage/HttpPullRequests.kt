package com.ade.storage

import com.ade.ConditionalOnWorker
import com.ade.domain.GitHubConnection
import com.ade.domain.PullRequests
import com.ade.domain.Task
import com.fasterxml.jackson.annotation.JsonProperty
import org.springframework.core.ParameterizedTypeReference
import org.springframework.http.MediaType
import org.springframework.stereotype.Component
import org.springframework.web.client.RestClient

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
        .exchange { _, response -> response.read(201, object : ParameterizedTypeReference<PullRequestJson>() {}) }
        .htmlUrl

    private fun <T : Any> RestClient.RequestHeadersSpec.ConvertibleClientHttpResponse.read(expected: Int, type: ParameterizedTypeReference<T>): T {
        // GitHub는 거절한 이유를 본문에 적는다.
        check(statusCode.value() == expected) { "status=$statusCode, body=${bodyTo(String::class.java)?.take(500)}" }
        return checkNotNull(bodyTo(type)) { "응답이 비어 있다" }
    }

    private class NewPullRequestJson(val title: String, val head: String, val base: String, val body: String)

    private class PullRequestJson(@param:JsonProperty("html_url") val htmlUrl: String)
}
