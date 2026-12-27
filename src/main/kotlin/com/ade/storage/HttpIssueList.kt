package com.ade.storage

import com.ade.ConditionalOnAppMode
import com.ade.domain.GitHubUnavailableException
import com.ade.domain.IssueAuthor
import com.ade.domain.IssueList
import com.ade.domain.IssuePage
import com.ade.domain.ListedIssue
import com.ade.domain.RepositoryRef
import com.fasterxml.jackson.annotation.JsonProperty
import java.time.Instant
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.ObjectProvider
import org.springframework.core.ParameterizedTypeReference
import org.springframework.stereotype.Component
import org.springframework.web.client.RestClient

// GitHub REST API로 이슈의 목록을 읽는다.
@Component
@ConditionalOnAppMode
class HttpIssueList(
    // worker를 끈 서버에는 없을 수 있다. 그래도 다른 화면은 열려야 한다.
    private val gitHub: ObjectProvider<GitHubApi>,
) : IssueList {
    private val log: Logger = LoggerFactory.getLogger(javaClass)

    // GitHub는 PR도 이슈로 세어 함께 준다. 서버가 PR을 많이 열어 두면 한 쪽이 모두 PR일 수 있어, 처음부터 읽으며 PR을 빼고 센다.
    override fun findOpen(repository: RepositoryRef, page: Int): IssuePage = read(repository) { rest ->
        val until: Long = (page + 1L) * IssuePage.SIZE
        val found: MutableList<ListedIssue> = mutableListOf()
        var number = 1
        do {
            val items: List<IssueJson> = rest.get("/issues?state=open&per_page=$PAGE_SIZE&page=$number", object : ParameterizedTypeReference<List<IssueJson>>() {}).orEmpty()
            found += items.filter { it.pullRequest == null }.map { it.toIssue() }
            number++
            // 다음 쪽이 있는지 알려고 하나 더 찾는다.
        } while (items.size == PAGE_SIZE && found.size <= until && number <= MAX_READS)
        IssuePage(found.drop((until - IssuePage.SIZE).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()).take(IssuePage.SIZE), hasNext = found.size > until)
    }

    override fun find(repository: RepositoryRef, number: Int): ListedIssue? = read(repository) { rest ->
        rest.get("/issues/$number", object : ParameterizedTypeReference<IssueJson>() {}, isMissing = { it == 404 || it == 410 || it == 301 })?.takeIf { it.pullRequest == null }?.toIssue()
    }

    private fun <T> read(repository: RepositoryRef, action: (RestClient) -> T): T {
        val api: GitHubApi = gitHub.ifAvailable ?: throw GitHubUnavailableException("GitHub를 쓰지 않는 서버다")
        return try {
            callGitHub { action(api.open(repository).rest) }
        } catch (e: IllegalStateException) {
            log.warn("GitHub의 이슈를 읽지 못했다: repo={}, {}", repository.name, e.toString())
            throw e
        }
    }

    private fun <T : Any> RestClient.get(path: String, type: ParameterizedTypeReference<T>, isMissing: (Int) -> Boolean = { false }): T? = get().uri(path).exchange { _, response ->
        when {
            response.statusCode.value() == 200 -> response.bodyTo(type)
            isMissing(response.statusCode.value()) -> null
            else -> throw response.failure()
        }
    }

    private class IssueJson(
        val number: Int,
        val title: String,
        val state: String,
        // 지워진 계정이면 없다.
        val user: UserJson?,
        @param:JsonProperty("author_association") val authorAssociation: String,
        @param:JsonProperty("updated_at") val updatedAt: Instant,
        // PR에만 있다.
        @param:JsonProperty("pull_request") val pullRequest: Map<String, Any?>?,
    ) {
        fun toIssue() = ListedIssue(number, title, IssueAuthor(user?.login ?: "ghost", authorAssociation), isOpen = state == "open", updatedAt)
    }

    private class UserJson(val login: String)

    companion object {
        // 열린 이슈와 PR을 1000개까지만 읽는다. 화면을 한 번 여는 데 GitHub를 그보다 많이 부르지 않는다.
        private const val MAX_READS = 10
    }
}
