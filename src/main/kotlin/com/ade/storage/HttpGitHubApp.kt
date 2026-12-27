package com.ade.storage

import com.ade.ConditionalOnAppMode
import com.ade.domain.GitHubApp
import com.ade.domain.GitHubAppIdentity
import com.ade.domain.GitHubEndpoint
import com.ade.domain.GitHubInstallation
import com.ade.domain.GitHubRepository
import com.ade.domain.GitHubUnavailableException
import com.ade.domain.InstallationToken
import com.ade.domain.InstallationTokenIssuer
import com.ade.domain.RepositoryAccessLostException
import java.security.Signature
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.Base64
import org.springframework.http.MediaType
import org.springframework.stereotype.Component
import org.springframework.web.client.RestClient
import tools.jackson.databind.JsonNode

// App으로서 GitHub를 부른다. private key로 서명한 짧은 증명(JWT)을 요청마다 새로 만든다.
// https://docs.github.com/en/rest/apps/apps
@Component
@ConditionalOnAppMode
class HttpGitHubApp(
    endpoint: GitHubEndpoint,
    private val identity: GitHubAppIdentity,
    private val clock: Clock,
) : GitHubApp, InstallationTokenIssuer {
    private val rest: RestClient = appRestClient(endpoint)

    override fun findInstallations(): List<GitHubInstallation> = callGitHub {
        rest.getPages("/app/installations", createProof(), name = null).flatMap { it.values() }.map(::toInstallation)
    }

    override fun findInstallation(id: Long): GitHubInstallation? = callGitHub {
        rest.get().uri("/app/installations/$id").headers { it.setBearerAuth(createProof()) }.exchange { _, response ->
            when (response.statusCode.value()) {
                200 -> toInstallation(response.json())
                404 -> null
                else -> throw response.failure()
            }
        }
    }

    override fun findRepositories(installationId: Long): List<GitHubRepository> = callGitHub {
        // 목록만 읽는 token이다. 저장소의 내용은 볼 수 없다. 한 번 쓰고 버린다.
        val token: String = createToken(installationId, mapOf("permissions" to mapOf("metadata" to "read"))) { it }.value
        val pages: List<JsonNode> = rest.getPages("/installation/repositories", token, name = "repositories")
        val found: List<GitHubRepository> = pages.flatMap { it.path("repositories").values() }.map { toRepository(it, installationId) }.distinctBy { it.id }
        // 읽는 사이에 목록이 바뀌면 쪽의 사이에서 빠지는 것이 생긴다. 그대로 믿으면 볼 수 있는 저장소를 막는다.
        if (pages.any { it.path("total_count").asInt(-1) != found.size }) throw GitHubUnavailableException("저장소의 목록이 읽는 사이에 바뀌었다: installation=$installationId")
        found
    }

    override fun issue(installationId: Long, repositoryId: Long): InstallationToken = callGitHub {
        createToken(installationId, mapOf("repository_ids" to listOf(repositoryId), "permissions" to PERMISSIONS)) { failure ->
            if (failure is IllegalStateException) RepositoryAccessLostException("GitHub App으로 저장소를 볼 수 없거나, App에 필요한 권한이 없습니다.").apply { initCause(failure) } else failure
        }
    }

    // refuse는 GitHub가 설치나 저장소, App을 받아들이지 않았을 때의 예외를 바꾼다.
    private fun createToken(installationId: Long, request: Map<String, Any>, refuse: (RuntimeException) -> RuntimeException): InstallationToken =
        rest.post().uri("/app/installations/$installationId/access_tokens").headers { it.setBearerAuth(createProof()) }.contentType(MediaType.APPLICATION_JSON).body(request)
            .exchange { _, response ->
                when (response.statusCode.value()) {
                    201 -> response.json().let { InstallationToken(it.path("token").asString(), Instant.parse(it.path("expires_at").asString())) }
                    // 멈춘 설치는 403, 지운 설치는 404, 볼 수 없는 저장소나 받지 않은 권한은 422다.
                    in REFUSED -> throw refuse(response.failure())
                    else -> throw response.failure()
                }
            }

    // GitHub는 10분까지만 받는다. 시계가 조금 어긋나도 되도록 1분 전에 만든 것으로 하고, 끝나는 때도 1분을 남긴다.
    private fun createProof(): String {
        val now: Instant = Instant.now(clock)
        val claims = """{"iat":${now.minus(SKEW).epochSecond},"exp":${now.plus(LIFETIME).minus(SKEW).epochSecond},"iss":"${identity.id}"}"""
        val content: String = listOf("""{"alg":"RS256","typ":"JWT"}""", claims).joinToString(".") { BASE64.encodeToString(it.toByteArray()) }
        val signature: ByteArray = Signature.getInstance("SHA256withRSA").apply {
            initSign(identity.privateKey)
            update(content.toByteArray())
        }.sign()
        return "$content.${BASE64.encodeToString(signature)}"
    }

    companion object {
        private val BASE64: Base64.Encoder = Base64.getUrlEncoder().withoutPadding()
        private val LIFETIME: Duration = Duration.ofMinutes(10)
        private val SKEW: Duration = Duration.ofMinutes(1)
        private val REFUSED: Set<Int> = setOf(401, 403, 404, 422)

        // 서버가 하는 일에 필요한 것만 받는다: 이슈와 댓글, clone과 push, PR, CI의 로그.
        private val PERMISSIONS: Map<String, String> = mapOf("metadata" to "read", "contents" to "write", "issues" to "write", "pull_requests" to "write", "actions" to "read")
    }
}
