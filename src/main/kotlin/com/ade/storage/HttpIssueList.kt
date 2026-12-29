package com.ade.storage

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
class HttpIssueList(
    // worker를 끈 서버에는 없을 수 있다. 그래도 다른 화면은 열려야 한다.
    private val gitHub: ObjectProvider<GitHubApi>,
    private val goalRepository: GoalRepository,
    private val filedIssueRepository: FiledIssueRepository,
) : IssueList {
    private val log: Logger = LoggerFactory.getLogger(javaClass)

    // GitHub는 PR도 이슈로 세어 함께 준다. 서버가 PR을 많이 열어 두면 한 쪽이 모두 PR일 수 있어, 처음부터 읽으며 PR을 빼고 센다.
    override fun findOpen(repository: RepositoryRef, page: Int): IssuePage = read(repository) { rest ->
        val until: Long = (page + 1L) * IssuePage.SIZE
        // 다음 쪽이 있는지 알려고 하나 더 찾는다.
        val found: List<IssueJson> = rest.readOpen(until + 1)
        val shown: List<IssueJson> = found.drop((until - IssuePage.SIZE).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()).take(IssuePage.SIZE)
        IssuePage(toIssues(repository, shown), hasNext = found.size > until)
    }

    override fun findAllOpen(repository: RepositoryRef): List<ListedIssue> = read(repository) { rest -> toIssues(repository, rest.readOpen(Long.MAX_VALUE)) }

    // 열린 이슈를 count개까지 읽는다. 한 번에 읽은 것은 넘쳐도 모두 돌려준다.
    private fun RestClient.readOpen(count: Long): List<IssueJson> {
        val found: MutableList<IssueJson> = mutableListOf()
        var number = 1
        do {
            val items: List<IssueJson> = get("/issues?state=open&per_page=$PAGE_SIZE&page=$number", object : ParameterizedTypeReference<List<IssueJson>>() {}).orEmpty()
            found += items.filter { it.pullRequest == null }
            number++
        } while (items.size == PAGE_SIZE && found.size < count && number <= MAX_READS)
        return found
    }

    override fun find(repository: RepositoryRef, number: Int): ListedIssue? = read(repository) { rest ->
        rest.get("/issues/$number", object : ParameterizedTypeReference<IssueJson>() {}, isMissing = { it == 404 || it == 410 || it == 301 })?.takeIf { it.pullRequest == null }?.let { toIssues(repository, listOf(it)).single() }
    }

    // 서버가 만든 이슈의 글쓴이는 저장소에 권한이 없는 bot으로 보인다. 서버가 만들었다고 적어 둔 번호로 가린다.
    private fun toIssues(repository: RepositoryRef, issues: List<IssueJson>): List<ListedIssue> {
        val numbers: List<Int> = issues.map { it.number }
        val created: Map<Int, Boolean> = repository.projectId?.let { project -> goalRepository.findCreated(project, numbers) }.orEmpty()
        val filed: Set<Int> = repository.projectId?.let { project -> filedIssueRepository.findNumbers(project, numbers) }.orEmpty()
        return issues.map {
            val author = IssueAuthor(it.user?.login ?: "ghost", it.authorAssociation, isServer = it.number in created || it.number in filed)
            ListedIssue(it.number, it.title, author, isOpen = it.state == "open", it.updatedAt, isGoal = created[it.number] == true, isDeclined = it.state == "closed" && it.stateReason in DECLINED)
        }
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
        // 닫힌 이슈에만 있다.
        @param:JsonProperty("state_reason") val stateReason: String?,
        // 지워진 계정이면 없다.
        val user: UserJson?,
        @param:JsonProperty("author_association") val authorAssociation: String,
        @param:JsonProperty("updated_at") val updatedAt: Instant,
        // PR에만 있다.
        @param:JsonProperty("pull_request") val pullRequest: Map<String, Any?>?,
    )

    private class UserJson(val login: String)

    companion object {
        // 열린 이슈와 PR을 1000개까지만 읽는다. 화면을 한 번 여는 데 GitHub를 그보다 많이 부르지 않는다.
        private const val MAX_READS = 10
        private val DECLINED: Set<String> = setOf("not_planned", "duplicate")
    }
}
