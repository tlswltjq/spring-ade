package com.ade.storage

import com.ade.ConditionalOnAppMode
import com.ade.domain.GitHubEndpoint
import com.ade.domain.GitHubUser
import com.ade.domain.GitHubUsers
import com.ade.domain.LoginExpiredException
import com.ade.domain.UserToken
import org.springframework.http.HttpHeaders
import org.springframework.stereotype.Component
import org.springframework.web.client.RestClient

// 로그인한 사람을 GitHub REST API로 읽는다. https://docs.github.com/en/rest/users/users#get-the-authenticated-user
@Component
@ConditionalOnAppMode
class HttpGitHubUsers(
    endpoint: GitHubEndpoint,
) : GitHubUsers {
    private val client: RestClient = anonymousRestClient().mutate()
        .baseUrl(endpoint.apiUrl)
        .defaultHeader(HttpHeaders.ACCEPT, "application/vnd.github+json")
        .defaultHeader("X-GitHub-Api-Version", "2022-11-28")
        .build()

    override fun findOwner(token: UserToken): GitHubUser = callGitHub {
        client.get().uri("/user").headers { it.setBearerAuth(token.value) }.exchange { _, response ->
            when (response.statusCode.value()) {
                200 -> checkNotNull(response.bodyTo(UserAnswer::class.java)) { "응답이 비어 있다" }.let { GitHubUser(it.id, it.login) }
                401 -> throw LoginExpiredException()
                else -> throw response.failure()
            }
        }
    }

    private class UserAnswer(val id: Long, val login: String)
}
