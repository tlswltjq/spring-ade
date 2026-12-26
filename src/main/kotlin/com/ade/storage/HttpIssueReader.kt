package com.ade.storage

import com.ade.ConditionalOnWorker
import com.ade.domain.GitHubConnection
import com.ade.domain.GitHubUnavailableException
import com.ade.domain.Issue
import com.ade.domain.IssueAuthor
import com.ade.domain.IssueComment
import com.ade.domain.IssueReader
import com.ade.domain.TaskPreparationException
import com.fasterxml.jackson.annotation.JsonProperty
import java.time.Instant
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import org.springframework.core.ParameterizedTypeReference
import org.springframework.stereotype.Component
import org.springframework.web.client.RestClient

// GitHub REST API로 이슈와 댓글을 읽는다.
@Component
@ConditionalOnWorker
class HttpIssueReader(
    gitHubConnection: GitHubConnection,
) : IssueReader {
    private val restClient: RestClient = gitHubRestClient(gitHubConnection)
    private val log: Logger = LoggerFactory.getLogger(javaClass)

    override fun find(repo: String, number: Int): Issue? = try {
        callGitHub { read(repo, number) }
    } catch (e: GitHubUnavailableException) {
        throw e
    } catch (e: RuntimeException) {
        log.error("GitHub 이슈를 읽지 못했다: repo={}, issue={}", repo, number, e)
        throw TaskPreparationException("GitHub에서 이슈를 읽지 못했습니다. token의 권한을 확인해 주세요.")
    }

    private fun read(repo: String, number: Int): Issue? {
        val issue: IssueJson = get("/repos/$repo/issues/$number", object : ParameterizedTypeReference<IssueJson>() {})
            ?: return null
        val author: IssueAuthor = author(issue.user, issue.authorAssociation)
        return Issue(
            number = number,
            title = issue.title,
            body = issue.body.orEmpty(),
            author = author,
            // 쓰지 않을 이슈의 댓글까지 받지 않는다. 공개 저장소에는 누구나 이슈와 댓글을 얼마든지 쓸 수 있다.
            comments = if (author.trusted) comments(repo, number) else emptyList(),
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
            when (response.statusCode.value()) {
                200 -> response.bodyTo(type)
                301, 404, 410 -> null
                else -> throw response.failure()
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
        private const val PAGE_SIZE = 100
    }
}
