package com.ade.storage

import com.ade.ConditionalOnWorker
import com.ade.domain.ClosedIssue
import com.ade.domain.GitHubAppIdentity
import com.ade.domain.GitHubUnavailableException
import com.ade.domain.IssueAuthor
import com.ade.domain.IssueLabel
import com.ade.domain.IssueText
import com.ade.domain.IssueTracker
import com.ade.domain.LabelChange
import com.ade.domain.Labeler
import com.ade.domain.OpenIssue
import com.ade.domain.RepositoryRef
import com.fasterxml.jackson.annotation.JsonProperty
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap
import org.springframework.beans.factory.ObjectProvider
import org.springframework.core.ParameterizedTypeReference
import org.springframework.http.HttpHeaders
import org.springframework.http.MediaType
import org.springframework.stereotype.Component
import org.springframework.util.StreamUtils
import org.springframework.web.client.RestClient
import tools.jackson.databind.JsonNode

// GitHub REST API로 이슈를 읽고 라벨을 붙이고 뗀다.
@Component
@ConditionalOnWorker
class HttpIssueTracker(
    private val gitHub: GitHubApi,
    private val goalRepository: GoalRepository,
    private val filedIssueRepository: FiledIssueRepository,
    // ade.mode=app에만 있다.
    private val identity: ObjectProvider<GitHubAppIdentity>,
) : IssueTracker {
    // 저장소에 있다고 확인한 라벨. 라벨을 붙일 때마다 확인하지 않으려고 기억한다.
    private val knownLabels: MutableSet<Pair<String, IssueLabel>> = ConcurrentHashMap.newKeySet()

    override fun findOpen(repository: RepositoryRef): List<OpenIssue> = readOpen(repository, NEWEST_OPEN) { _, count -> count >= IssueTracker.MAX_ISSUES }

    // 최근에 등록한 것부터 읽으므로, 쪽의 마지막 것이 since보다 앞이면 뒤의 쪽에는 since 이후의 것이 없다.
    override fun findOpenSince(repository: RepositoryRef, since: Instant): List<OpenIssue> =
        readOpen(repository, NEWEST_OPEN) { page, count -> count >= IssueTracker.MAX_ISSUES && page.last().createdAt.isBefore(since) }

    override fun findOpen(repository: RepositoryRef, label: IssueLabel): List<OpenIssue> =
        readOpen(repository, "/issues?state=open&labels={label}&sort=created&direction=asc&", label.text) { _, _ -> false }

    // 마지막 쪽까지 읽는다. 그 전이라도 isEnough면 그만둔다. isEnough에는 방금 읽은 쪽과, PR을 포함해 지금까지 읽은 수를 준다.
    private fun readOpen(repository: RepositoryRef, path: String, vararg variables: Any, isEnough: (List<IssueJson>, Int) -> Boolean): List<OpenIssue> = call(repository) { rest ->
        // PR과 중복 이슈는 쪽마다 버린다. 조회 범위는 GitHub가 보낸 전체 건수로 계산한다.
        val found = linkedMapOf<Int, IssueJson>()
        var count = 0
        var number = 1
        do {
            val page: List<IssueJson> = rest.getPage(path, number, ISSUES, *variables)
            for (issue in page) if (issue.pullRequest == null) found.putIfAbsent(issue.number, issue)
            count += page.size
            number++
        } while (page.size == PAGE_SIZE && !isEnough(page, count))
        toOpenIssues(repository, found.values)
    }

    override fun find(repository: RepositoryRef, number: Int): OpenIssue? = readIssue(repository, number)?.takeIf { it.pullRequest == null && it.state == "open" }?.let { toOpenIssues(repository, listOf(it)).single() }

    override fun findAuthor(repository: RepositoryRef, number: Int): IssueAuthor? = readIssue(repository, number)?.takeIf { it.pullRequest == null }?.let { toOpenIssues(repository, listOf(it)).single().author }

    override fun findLabels(repository: RepositoryRef, number: Int): Set<String>? = readIssue(repository, number)?.takeIf { it.state == "open" }?.labels?.map { labelName(it) }?.toSet()

    // PR도 이슈로 읽힌다. 없으면 null이다.
    private fun readIssue(repository: RepositoryRef, number: Int): IssueJson? = call(repository) { rest ->
        val issue: IssueJson? = rest.get().uri("/issues/$number").exchange { _, response ->
            when (response.statusCode.value()) {
                200 -> checkNotNull(response.bodyTo(IssueJson::class.java)) { "응답이 비어 있다" }
                in MISSING -> null
                else -> throw response.failure()
            }
        }
        // 저장소의 이름이 바뀌었거나 볼 권한을 잃어도 같은 응답이 온다. 이슈가 없는 것으로 보면 안 된다.
        if (issue == null) rest.checkRepository()
        issue
    }

    override fun findReadme(repository: RepositoryRef): String? = call(repository) { rest ->
        rest.get().uri("/readme").header(HttpHeaders.ACCEPT, "application/vnd.github.raw+json").exchange { _, response ->
            when (response.statusCode.value()) {
                200 -> StreamUtils.copyToString(response.body, Charsets.UTF_8)
                404 -> null
                else -> throw response.failure()
            }
        }
    }

    override fun findIntent(repository: RepositoryRef): String? = call(repository) { rest ->
        val intent: String? = rest.get().uri("/contents/INTENT.md").header(HttpHeaders.ACCEPT, "application/vnd.github.raw+json").exchange { _, response ->
            when (response.statusCode.value()) {
                200 -> StreamUtils.copyToString(response.body, Charsets.UTF_8)
                404 -> null
                else -> throw response.failure()
            }
        }
        // 파일이 없을 때와 저장소를 볼 수 없을 때의 상태 코드가 같다. 없는 것으로 보면 완료 조건을 확인하지 않고 시작한다.
        if (intent == null) rest.checkRepository()
        intent?.ifBlank { null }
    }

    override fun findRecentlyClosed(repository: RepositoryRef): List<ClosedIssue> = call(repository) { rest ->
        rest.getPage("/issues?state=closed&sort=updated&direction=desc&", 1, ISSUES)
            .filter { it.pullRequest == null }
            .take(MAX_CLOSED)
            .map { ClosedIssue(it.number, it.title, isDropped = it.stateReason in DROPPED) }
    }

    // 저장소에 없는 라벨을 이슈에 붙이면 GitHub가 설명 없는 회색 라벨을 만든다. 그래서 먼저 만들어 둔다.
    override fun addLabels(repository: RepositoryRef, number: Int, labels: Set<IssueLabel>) {
        if (labels.isEmpty()) return
        call(repository) { rest ->
            labels.forEach { label ->
                val key: Pair<String, IssueLabel> = repository.key to label
                if (key !in knownLabels) {
                    rest.createLabelIfMissing(label)
                    knownLabels += key
                }
            }
            val isMissing: Boolean = rest.post().uri("/issues/$number/labels").contentType(MediaType.APPLICATION_JSON).body(mapOf("labels" to labels.map { it.text })).exchange { _, response ->
                val status: Int = response.statusCode.value()
                if (status != 200 && status !in MISSING) throw response.failure()
                status != 200
            }
            // 이슈가 없을 때와 저장소를 볼 수 없을 때의 상태 코드가 같다.
            if (isMissing) rest.checkRepository()
        }
    }

    override fun removeLabel(repository: RepositoryRef, number: Int, label: IssueLabel) = call(repository) { rest ->
        rest.delete().uri("/issues/$number/labels/{name}", label.text).exchange { _, response ->
            val status: Int = response.statusCode.value()
            if (status != 200 && status !in MISSING) throw response.failure()
        }
    }

    override fun findLabeled(repository: RepositoryRef, label: IssueLabel): Set<Int> = call(repository) { rest ->
        val found: MutableSet<Int> = mutableSetOf()
        var number = 1
        do {
            val page: List<IssueJson> = rest.getPage("/issues?state=open&labels={label}&", number, ISSUES, label.text)
            found += page.filter { issue -> issue.labels.any { label.matches(labelName(it)) } }.map { it.number }
            number++
        } while (page.size == PAGE_SIZE && number <= MAX_READS)
        found
    }

    override fun findLabelChange(repository: RepositoryRef, number: Int, label: IssueLabel): LabelChange? = call(repository) { rest ->
        rest.findLastChange(number, label)?.let {
            LabelChange(it.event == "labeled", it.actor?.login ?: "ghost", it.actor?.id, isServer = it.actor != null && isServer(it.actor, it.app), isBot = it.actor?.isBot == true, it.createdAt)
        }
    }

    override fun findLabeler(repository: RepositoryRef, number: Int, label: IssueLabel): Labeler? = call(repository) { rest ->
        val last: EventJson? = rest.findLastChange(number, label)
        last?.takeIf { it.event == "labeled" }?.let { Labeler(it.actor?.login ?: "ghost", isServer = it.actor != null && isServer(it.actor, it.app), it.createdAt) }
    }

    override fun wasRemoved(repository: RepositoryRef, number: Int, label: IssueLabel): Boolean = call(repository) { rest ->
        rest.readNewestEvents(number).any { it.event == "unlabeled" && label.matches(it.label?.name.orEmpty()) }
    }

    private fun RestClient.findLastChange(number: Int, label: IssueLabel): EventJson? =
        readNewestEvents(number).firstOrNull { (it.event == "labeled" || it.event == "unlabeled") && label.matches(it.label?.name.orEmpty()) }

    override fun canWrite(repository: RepositoryRef, login: String): Boolean = call(repository) { rest ->
        rest.get().uri("/collaborators/{login}/permission", login).exchange { _, response ->
            when (response.statusCode.value()) {
                // maintain은 write, triage는 read로 온다.
                200 -> response.bodyTo(PermissionJson::class.java)?.permission in WRITERS
                404 -> false
                else -> throw response.failure()
            }
        }
    }

    // 담당자가 될 수 없는 계정은 GitHub가 오류 없이 뺀다. 응답의 담당자 목록에 있는지로 확인한다.
    override fun assign(repository: RepositoryRef, number: Int, login: String): Boolean = call(repository) { rest ->
        val assigned: Boolean? = rest.post().uri("/issues/$number/assignees").contentType(MediaType.APPLICATION_JSON).body(mapOf("assignees" to listOf(login))).exchange { _, response ->
            when (response.statusCode.value()) {
                201 -> response.bodyTo(AssignedJson::class.java)?.assignees.orEmpty().any { it.login.equals(login, ignoreCase = true) }
                // 담당자를 더 지정할 수 없는 이슈다. 다시 해도 같으므로 지정하지 못했다고 알린다.
                422 -> false
                in MISSING -> null
                else -> throw response.failure()
            }
        }
        // 이슈가 없을 때와 저장소를 볼 수 없을 때의 상태 코드가 같다.
        if (assigned == null) rest.checkRepository()
        assigned == true
    }

    // 다른 저장소의 이슈가 막고 있을 수도 있다. 그 번호도 함께 돌려준다.
    override fun findOpenBlockers(repository: RepositoryRef, number: Int): List<Int> = call(repository) { rest ->
        rest.readAll("/issues/$number/dependencies/blocked_by", BLOCKERS).orEmpty().filter { it.state == "open" }.map { it.number }
    }

    // REST API는 제목이나 본문을 언제 고쳤는지 알려 주지 않는다. 본문을 고친 때와 제목을 바꾼 때를 따로 읽어 나중 것을 돌려준다.
    override fun findText(repository: RepositoryRef, number: Int): IssueText? = callGitHub {
        val api: RepositoryApi = gitHub.open(repository)
        val variables: Map<String, Any> = mapOf("owner" to api.name.substringBefore('/'), "name" to api.name.substringAfter('/'), "number" to number)
        val answer: TextJson = api.graphQl.post().contentType(MediaType.APPLICATION_JSON).body(mapOf("query" to TEXT_QUERY, "variables" to variables)).exchange { _, response ->
            if (response.statusCode.value() != 200) throw response.failure()
            checkNotNull(response.bodyTo(TextJson::class.java)) { "응답이 비어 있다" }
        }
        val issue: TextJson.IssueJson? = answer.data?.repository?.issue
        val errors: List<TextJson.ErrorJson> = answer.errors.orEmpty()
        when {
            issue != null -> IssueText(issue.title, issue.bodyText.replace(BLANK_LINES, "\n\n"), editedAt = (issue.renames.nodes.map { it.createdAt } + listOfNotNull(issue.lastEditedAt)).maxOrNull())
            // GraphQL은 실패해도 상태 코드가 200이다.
            errors.any { it.type == "RATE_LIMITED" } -> throw GitHubUnavailableException(errors.first().message)
            answer.data?.repository != null && errors.all { it.type == "NOT_FOUND" } -> null
            else -> error("GitHub가 이슈의 내용을 돌려주지 않았다: ${errors.joinToString { it.message }.take(500)}")
        }
    }

    // ADE가 만든 이슈의 작성자는 저장소에 권한이 없는 bot으로 나온다. ADE가 만들었다고 기록해 둔 번호로 구분한다.
    private fun toOpenIssues(repository: RepositoryRef, issues: Collection<IssueJson>): List<OpenIssue> {
        val numbers: List<Int> = issues.map { it.number }
        val created: Set<Int> = repository.projectId?.let { project -> goalRepository.findCreated(project, numbers).keys + filedIssueRepository.findNumbers(project, numbers) }.orEmpty()
        return issues.map {
            OpenIssue(
                it.number,
                it.title,
                IssueAuthor(it.user?.login ?: "ghost", it.authorAssociation, it.user?.id, isServer = it.number in created),
                it.labels.map(::labelName).filter(String::isNotEmpty).toSet(),
                it.assignees.orEmpty().map { user -> user.login },
                it.createdAt,
                // 사람이 App(예: Claude)을 통해 등록한 이슈에도 App이 적혀 온다. 작성자가 bot일 때만 App이 등록한 것이다.
                appId = if (it.user?.isBot == true) it.app?.id else null,
                updatedAt = it.updatedAt,
            )
        }
    }

    private fun labelName(label: JsonNode): String = if (label.isString) label.asString() else label.path("name").asString("")

    // 어느 App이 했는지 알려 주지 않으면 이름으로 판단한다. 확실하지 않으면 ADE가 아닌 것으로 본다.
    private fun isServer(actor: UserJson, app: AppJson?): Boolean {
        val own: GitHubAppIdentity = identity.ifAvailable ?: return false
        if (!actor.isBot) return false
        return if (app != null) app.id == own.id else own.slug != null && actor.login.equals("${own.slug}[bot]", ignoreCase = true)
    }

    private fun RestClient.createLabelIfMissing(label: IssueLabel) {
        val exists: Boolean = get().uri("/labels/{name}", label.text).exchange { _, response ->
            when (response.statusCode.value()) {
                200 -> true
                404 -> false
                else -> throw response.failure()
            }
        }
        if (exists) return
        val body: Map<String, String> = mapOf("name" to label.text, "color" to label.color, "description" to label.description)
        post().uri("/labels").contentType(MediaType.APPLICATION_JSON).body(body).exchange { _, response ->
            if (response.statusCode.value() != 201) {
                val failure: RuntimeException = response.failure()
                // 확인한 뒤에 다른 곳에서 먼저 만들었다.
                if (response.statusCode.value() != 422 || "already_exists" !in failure.message.orEmpty()) throw failure
            }
        }
    }

    private fun RestClient.checkRepository() = get().uri("").exchange { _, response ->
        if (response.statusCode.value() != 200) throw response.failure()
    }

    // 이슈의 이벤트를 나중 것부터 MAX_READS쪽까지 읽는다. GitHub는 오래된 것부터 주므로 마지막 쪽부터 읽는다. 이벤트가 아주 많아도 마지막에 붙인 라벨을 찾는다.
    private fun RestClient.readNewestEvents(number: Int): Sequence<EventJson> = sequence {
        val first: EventPage = readEvents(number, 1)
        (first.last downTo maxOf(2, first.last - MAX_READS + 1)).forEach { yieldAll(readEvents(number, it).events.asReversed()) }
        if (first.last <= MAX_READS) yieldAll(first.events.asReversed())
    }

    private fun RestClient.readEvents(number: Int, page: Int): EventPage = get().uri("/issues/$number/events?per_page=$PAGE_SIZE&page=$page").exchange { _, response ->
        when (response.statusCode.value()) {
            200 -> EventPage(checkNotNull(response.bodyTo(EVENTS)) { "응답이 비어 있다" }, last = response.headers.getFirst(HttpHeaders.LINK)?.let { lastPageOf(it) } ?: page)
            in MISSING -> EventPage(emptyList(), last = page)
            else -> throw response.failure()
        }
    }

    // 마지막 쪽에 있으면 null이다. 뒤의 쪽이 더 있는데 어디까지인지 모르면, 옛 기록을 마지막 것으로 보지 않게 그만둔다.
    private fun lastPageOf(link: String): Int? =
        LAST_PAGE.find(link)?.groupValues?.get(1)?.toInt() ?: null.also { check("rel=\"next\"" !in link) { "이벤트의 마지막 쪽을 알 수 없다: $link" } }

    // 이슈에 딸린 목록을 MAX_READS쪽까지 읽는다. 이슈가 없으면 null이다.
    private fun <T : Any> RestClient.readAll(path: String, type: ParameterizedTypeReference<List<T>>): List<T>? {
        val found: MutableList<T> = mutableListOf()
        var number = 1
        do {
            val page: List<T> = get().uri("$path?per_page=$PAGE_SIZE&page=$number").exchange { _, response ->
                when (response.statusCode.value()) {
                    200 -> checkNotNull(response.bodyTo(type)) { "응답이 비어 있다" }
                    in MISSING -> null
                    else -> throw response.failure()
                }
            } ?: return null
            found += page
            number++
        } while (page.size == PAGE_SIZE && number <= MAX_READS)
        return found
    }

    private fun <T> call(repository: RepositoryRef, action: (RestClient) -> T): T = callGitHub { action(gitHub.open(repository).rest) }

    private class IssueJson(
        val number: Int,
        val title: String,
        val state: String,
        // 닫은 이유. 열린 이슈에는 없다.
        @param:JsonProperty("state_reason") val stateReason: String?,
        // 지워진 계정이면 없다.
        val user: UserJson?,
        @param:JsonProperty("author_association") val authorAssociation: String,
        // 이름만 오거나 객체로 온다.
        val labels: List<JsonNode>,
        val assignees: List<UserJson>?,
        @param:JsonProperty("created_at") val createdAt: Instant,
        @param:JsonProperty("updated_at") val updatedAt: Instant,
        // PR에만 있다.
        @param:JsonProperty("pull_request") val pullRequest: Map<String, Any?>?,
        @param:JsonProperty("performed_via_github_app") val app: AppJson?,
    )

    private class AssignedJson(val assignees: List<UserJson>?)

    private class UserJson(val login: String, val id: Long?, val type: String?) {
        val isBot: Boolean get() = type == "Bot"
    }

    private class AppJson(val id: Long)

    // last는 마지막 쪽의 번호다.
    private class EventPage(val events: List<EventJson>, val last: Int)

    private class EventJson(
        val event: String,
        // 지워진 계정이면 없다.
        val actor: UserJson?,
        val label: LabelJson?,
        @param:JsonProperty("created_at") val createdAt: Instant,
        @param:JsonProperty("performed_via_github_app") val app: AppJson?,
    )

    private class LabelJson(val name: String?)

    private class PermissionJson(val permission: String?)

    private class TextJson(val data: DataJson?, val errors: List<ErrorJson>?) {
        class DataJson(val repository: RepositoryJson?)

        class RepositoryJson(val issue: IssueJson?)

        class IssueJson(val title: String, val bodyText: String, val lastEditedAt: Instant?, val renames: RenamesJson)

        class RenamesJson(val nodes: List<RenameJson>)

        class RenameJson(val createdAt: Instant)

        class ErrorJson(val type: String?, val message: String)
    }

    private class BlockerJson(val number: Int, val state: String)

    companion object {
        private const val NEWEST_OPEN = "/issues?state=open&sort=created&direction=desc&"

        private const val MAX_CLOSED = 30

        // 이벤트가 아주 많은 이슈를 끝없이 읽지 않는다.
        private const val MAX_READS = 10

        // 표의 칸 사이에는 빈 줄이 여럿 들어 있다. 빈 줄이 수천 개 이어져도 stack이 넘치지 않게 되돌아가지 않는 반복(+)을 쓴다.
        private val BLANK_LINES = Regex("""\n(?:[ \t]*+\n){2,}+""")

        // 쪽이 더 있을 때만 온다. 예: <https://api.github.com/...?per_page=100&page=3>; rel="last"
        private val LAST_PAGE = Regex("""[?&]page=(\d+)[^>]*>; rel="last"""")

        // 이슈를 지웠거나 다른 저장소로 옮겼다. 붙어 있지 않은 라벨을 떼도 404다.
        private val MISSING: Set<Int> = setOf(301, 404, 410)
        private val DROPPED: Set<String> = setOf("not_planned", "duplicate")
        private val WRITERS: Set<String> = setOf("admin", "write")

        private val TEXT_QUERY: String = """
            query(${'$'}owner: String!, ${'$'}name: String!, ${'$'}number: Int!) {
              repository(owner: ${'$'}owner, name: ${'$'}name) {
                issue(number: ${'$'}number) {
                  title
                  bodyText
                  lastEditedAt
                  renames: timelineItems(last: 1, itemTypes: [RENAMED_TITLE_EVENT]) { nodes { ... on RenamedTitleEvent { createdAt } } }
                }
              }
            }
        """.trimIndent()

        private val ISSUES = object : ParameterizedTypeReference<List<IssueJson>>() {}
        private val EVENTS = object : ParameterizedTypeReference<List<EventJson>>() {}
        private val BLOCKERS = object : ParameterizedTypeReference<List<BlockerJson>>() {}
    }
}
