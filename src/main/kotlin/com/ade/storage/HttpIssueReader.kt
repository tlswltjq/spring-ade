package com.ade.storage

import com.ade.ConditionalOnWorker
import com.ade.domain.GitHubConnection
import com.ade.domain.Issue
import com.ade.domain.IssueAuthor
import com.ade.domain.IssueComment
import com.ade.domain.IssueReader
import com.ade.domain.TaskPreparationException
import com.fasterxml.jackson.annotation.JsonProperty
import java.net.http.HttpClient
import java.time.Duration
import java.time.Instant
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import org.springframework.core.ParameterizedTypeReference
import org.springframework.http.HttpHeaders
import org.springframework.http.client.JdkClientHttpRequestFactory
import org.springframework.stereotype.Component
import org.springframework.web.client.RestClient

// GitHub REST API로 이슈와 댓글을 읽는다.
@Component
@ConditionalOnWorker
class HttpIssueReader(
    gitHubConnection: GitHubConnection,
) : IssueReader {
    private val restClient: RestClient = RestClient.builder()
        .baseUrl(gitHubConnection.apiUrl)
        .requestFactory(
            // redirect는 따라가지 않는다. 다른 저장소로 옮겨진 이슈는 글쓴이와 저장소의 관계가 달라진다.
            JdkClientHttpRequestFactory(
                HttpClient.newBuilder().connectTimeout(TIMEOUT).followRedirects(HttpClient.Redirect.NEVER).build(),
            ).apply { setReadTimeout(TIMEOUT) },
        )
        .defaultHeader(HttpHeaders.ACCEPT, "application/vnd.github+json")
        .defaultHeader("X-GitHub-Api-Version", "2022-11-28")
        .apply { builder ->
            gitHubConnection.token?.let { builder.defaultHeader(HttpHeaders.AUTHORIZATION, "Bearer $it") }
        }
        .build()

    private val log: Logger = LoggerFactory.getLogger(javaClass)

    override fun find(repo: String, number: Int): Issue? = try {
        read(repo, number)
    } catch (e: RuntimeException) {
        log.error("GitHub 이슈를 읽지 못했다: repo={}, issue={}", repo, number, e)
        throw TaskPreparationException("GitHub에서 이슈를 읽지 못했습니다. token과 호출 한도를 확인해 주세요.")
    }

    private fun read(repo: String, number: Int): Issue? {
        val issue: IssueJson = get("/repos/$repo/issues/$number", object : ParameterizedTypeReference<IssueJson>() {})
            ?: return null
        return Issue(
            number = number,
            title = issue.title,
            body = issue.body.orEmpty(),
            author = author(issue.user, issue.authorAssociation),
            comments = comments(repo, number),
        )
    }

    private fun comments(repo: String, number: Int): List<IssueComment> {
        val comments: MutableList<CommentJson> = mutableListOf()
        do {
            val page: List<CommentJson> = get(
                "/repos/$repo/issues/$number/comments?per_page=$PAGE_SIZE&page=${comments.size / PAGE_SIZE + 1}",
                object : ParameterizedTypeReference<List<CommentJson>>() {},
            ).orEmpty()
            comments += page
        } while (page.size == PAGE_SIZE)
        return comments.map { IssueComment(it.body.orEmpty(), author(it.user, it.authorAssociation), it.createdAt) }
    }

    // 없거나(404), 지워졌거나(410), 옮겨졌으면(301) null이다.
    private fun <T : Any> get(path: String, type: ParameterizedTypeReference<T>): T? =
        restClient.get().uri(path).exchange { _, response ->
            when (val status: Int = response.statusCode.value()) {
                200 -> response.bodyTo(type)
                301, 404, 410 -> null
                else -> error("status=$status, path=$path")
            }
        }

    // 지워진 계정이면 user가 없다.
    private fun author(user: UserJson?, association: String): IssueAuthor = IssueAuthor(user?.login ?: "ghost", association)

    private class IssueJson(
        val title: String,
        val body: String?,
        val user: UserJson?,
        @param:JsonProperty("author_association") val authorAssociation: String,
    )

    private class CommentJson(
        val body: String?,
        val user: UserJson?,
        @param:JsonProperty("author_association") val authorAssociation: String,
        @param:JsonProperty("created_at") val createdAt: Instant,
    )

    private class UserJson(val login: String)

    companion object {
        private val TIMEOUT: Duration = Duration.ofSeconds(30)
        private const val PAGE_SIZE = 100
    }
}
