package com.ade.storage

import com.ade.ConditionalOnWorker
import com.ade.domain.GitHubEndpoint
import com.ade.domain.GitHubPictures
import com.ade.domain.IssueAuthor
import com.ade.domain.RepositoryRef
import com.fasterxml.jackson.annotation.JsonProperty
import java.net.URI
import java.net.URISyntaxException
import org.springframework.core.ParameterizedTypeReference
import org.springframework.http.HttpHeaders
import org.springframework.stereotype.Component
import org.springframework.web.client.RestClient

// 비공개 저장소에 붙인 그림은 원래의 주소(github.com/user-attachments)에서 token으로 받을 수 없다.
// GitHub는 글을 HTML로 바꿔 줄 때(body_html) 그림의 주소를 5분 동안 쓸 수 있는 것으로 바꿔 넣는다. 거기서 찾는다.
@Component
@ConditionalOnWorker
class HttpGitHubPictures(
    private val gitHub: GitHubApi,
    endpoint: GitHubEndpoint,
) : GitHubPictures {
    // 정해 둔 서버의 주소만 찾는다. 글을 쓴 사람이 서버에게 다른 곳을 부르게 할 수 없다.
    private val signedAddress = Regex(""""(${Regex.escape("${endpoint.pictureUrl}/")}[^"\s<>]+)"""")

    // 주소에 쓸 권한이 들어 있어 token을 보내지 않는다.
    private val pictureClient: RestClient = anonymousRestClient()

    override fun locate(repository: RepositoryRef, issue: Int, pullRequest: Int?, ids: Set<String>): Map<String, URI> = callGitHub {
        val rest: RestClient = gitHub.open(repository).rest.mutate().defaultHeaders { it.set(HttpHeaders.ACCEPT, "application/vnd.github.html+json") }.build()
        val found: MutableMap<String, URI> = mutableMapOf()
        // 이슈를 쓴 사람은 prompt를 쓸 때 확인했다.
        val sources: List<() -> List<WrittenJson>> = listOfNotNull(
            { listOfNotNull(readIssue(rest, issue)) },
            { readTrusted(rest, "/issues/$issue/comments") },
            pullRequest?.let { { readTrusted(rest, "/issues/$it/comments") } },
            pullRequest?.let { { readTrusted(rest, "/pulls/$it/comments") } },
            pullRequest?.let { { readTrusted(rest, "/pulls/$it/reviews") } },
        )
        for (read: () -> List<WrittenJson> in sources) {
            read().forEach { collect(it.html.orEmpty(), ids, found) }
            if (found.size == ids.size) break
        }
        found
    }

    private fun readIssue(rest: RestClient, number: Int): WrittenJson? = rest.get().uri("/issues/$number").exchange { _, response ->
        when (response.statusCode.value()) {
            200 -> response.bodyTo(WrittenJson::class.java)
            301, 404, 410 -> null
            else -> throw response.failure()
        }
    }

    // 누구나 댓글을 쓸 수 있다.
    private fun readTrusted(rest: RestClient, path: String): List<WrittenJson> =
        rest.getAll(path, object : ParameterizedTypeReference<List<WrittenJson>>() {}).filter { IssueAuthor("", it.authorAssociation).trusted }

    // 예: https://private-user-images.githubusercontent.com/<글쓴이>/<번호>-<그림의 id>.png?jwt=<서명>
    private fun collect(html: String, ids: Set<String>, found: MutableMap<String, URI>) = signedAddress.findAll(html).forEach { match ->
        val address: String = match.groupValues[1].replace("&amp;", "&")
        val id: String = ID.find(address.substringBefore('?'))?.value?.lowercase() ?: return@forEach
        if (id in ids && id !in found) toUri(address)?.let { found[id] = it }
    }

    private fun toUri(address: String): URI? = try {
        URI(address)
    } catch (_: URISyntaxException) {
        null
    }

    override fun download(address: URI, limit: Int): ByteArray = pictureClient.get().uri(address).exchange { _, response ->
        check(response.statusCode.value() == 200) { "그림을 받지 못했다: status=${response.statusCode}" }
        response.body.readNBytes(limit + 1)
    }

    // 이슈, 댓글, review에서 그림을 찾는 데 쓰는 것.
    private class WrittenJson(
        @param:JsonProperty("body_html") val html: String?,
        @param:JsonProperty("author_association") val authorAssociation: String,
    )

    companion object {
        private val ID = Regex("""[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}""", RegexOption.IGNORE_CASE)
    }
}
