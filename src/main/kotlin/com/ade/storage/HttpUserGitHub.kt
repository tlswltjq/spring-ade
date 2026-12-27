package com.ade.storage

import com.ade.ConditionalOnAppMode
import com.ade.domain.GitHubEndpoint
import com.ade.domain.GitHubInstallation
import com.ade.domain.LoginExpiredException
import com.ade.domain.UserGitHub
import com.ade.domain.UserRepository
import com.ade.domain.UserToken
import org.springframework.stereotype.Component
import org.springframework.web.client.RestClient
import tools.jackson.databind.JsonNode

// 로그인한 사람의 token으로 GitHub를 부른다. 그 사람과 App이 함께 볼 수 있는 것만 나온다.
// https://docs.github.com/en/rest/apps/installations
@Component
@ConditionalOnAppMode
class HttpUserGitHub(
    endpoint: GitHubEndpoint,
) : UserGitHub {
    private val rest: RestClient = appRestClient(endpoint)

    override fun findInstallations(token: UserToken): List<GitHubInstallation> = read(token, "/user/installations", "installations").map(::toInstallation).distinctBy { it.id }

    override fun findRepositories(token: UserToken, installationId: Long): List<UserRepository>? = try {
        read(token, "/user/installations/$installationId/repositories", "repositories")
            .map { UserRepository(toRepository(it, installationId), isAdmin = it.path("permissions").path("admin").asBoolean(false)) }.distinctBy { it.repository.id }
    } catch (e: NotVisibleException) {
        null
    }

    private fun read(token: UserToken, path: String, name: String): List<JsonNode> = callGitHub {
        rest.getPages(path, token.value, name) { status, failure ->
            when {
                // token이 끝났거나, 그 사람이 App에 준 권한을 거뒀다.
                status == 401 -> LoginExpiredException()
                status in NOT_VISIBLE && failure is IllegalStateException -> NotVisibleException()
                else -> failure
            }
        }.flatMap { it.path(name).values() }
    }

    private class NotVisibleException : RuntimeException()

    companion object {
        private val NOT_VISIBLE: Set<Int> = setOf(403, 404)
    }
}
