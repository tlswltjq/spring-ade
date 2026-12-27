package com.ade.storage

import com.ade.domain.GitHubApp
import com.ade.domain.GitHubAppIdentity
import com.ade.domain.GitHubEndpoint
import com.ade.domain.GitHubInstallation
import com.ade.domain.GitHubRepository
import com.ade.domain.InstallationStatus
import java.time.Clock
import org.springframework.http.HttpHeaders
import org.springframework.web.client.RestClient
import org.springframework.web.client.RestClient.RequestHeadersSpec.ConvertibleClientHttpResponse
import tools.jackson.databind.JsonNode

// 서버를 띄우지 않고 App으로서 부를 때 쓴다. 점검(preflight)이 쓴다.
fun connectGitHubApp(endpoint: GitHubEndpoint, identity: GitHubAppIdentity, clock: Clock): GitHubApp = HttpGitHubApp(endpoint, identity, clock)

// 저장소가 아니라 App이나 로그인한 사람으로서 GitHub를 부르는 client. redirect는 따라가지 않는다. token은 부를 때마다 넣는다.
internal fun appRestClient(endpoint: GitHubEndpoint): RestClient = RestClient.builder()
    .baseUrl(endpoint.apiUrl)
    .requestFactory(requestFactory())
    .defaultHeader(HttpHeaders.ACCEPT, "application/vnd.github+json")
    .defaultHeader("X-GitHub-Api-Version", "2022-11-28")
    .build()

internal fun ConvertibleClientHttpResponse.json(): JsonNode = checkNotNull(bodyTo(JsonNode::class.java)) { "응답이 비어 있다" }

// 목록을 끝까지 읽어 쪽마다의 응답을 돌려준다. name은 목록이 든 자리이고, 응답이 바로 목록이면 없다. refuse는 거절한 상태를 다른 예외로 바꾼다.
internal fun RestClient.getPages(path: String, token: String, name: String?, refuse: (Int, RuntimeException) -> RuntimeException = { _, failure -> failure }): List<JsonNode> {
    val pages: MutableList<JsonNode> = mutableListOf()
    do {
        val page: Page = get().uri("$path?per_page=$PAGE_SIZE&page=${pages.size + 1}").headers { it.setBearerAuth(token) }.exchange { _, response ->
            if (response.statusCode.value() != 200) throw refuse(response.statusCode.value(), response.failure())
            Page(response.json(), hasNext = "rel=\"next\"" in response.headers.getFirst(HttpHeaders.LINK).orEmpty())
        }
        pages.add(page.body)
        val size: Int = if (name == null) page.body.size() else page.body.path(name).size()
    } while (page.hasNext || size == PAGE_SIZE)
    return pages
}

private class Page(val body: JsonNode, val hasNext: Boolean)

// enterprise에 설치한 것은 login 대신 slug가 온다.
internal fun toInstallation(json: JsonNode) = GitHubInstallation(
    id = json.path("id").asLong(),
    accountId = json.path("account").path("id").asLong(),
    accountLogin = json.path("account").path("login").asString("").ifEmpty { json.path("account").path("slug").asString("") },
    status = if (json.path("suspended_at").asString("").isEmpty()) InstallationStatus.ACTIVE else InstallationStatus.SUSPENDED,
    permissions = json.path("permissions").properties().associate { it.key to it.value.asString("") },
)

internal fun toRepository(json: JsonNode, installationId: Long) = GitHubRepository(
    id = json.path("id").asLong(),
    installationId = installationId,
    name = json.path("full_name").asString(),
    defaultBranch = json.path("default_branch").asString("main"),
    isPrivate = json.path("private").asBoolean(true),
)
