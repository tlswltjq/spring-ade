package com.ade.storage

import com.ade.ConditionalOnWorker
import com.ade.domain.BaseComparison
import com.ade.domain.ChangedFile
import com.ade.domain.CommitAuthors
import com.ade.domain.GitHubUnavailableException
import com.ade.domain.MergeMethod
import com.ade.domain.MergeResult
import com.ade.domain.Mergeability
import com.ade.domain.OpenPullRequest
import com.ade.domain.PullRequestRejectedException
import com.ade.domain.PullRequestSnapshot
import com.ade.domain.PullRequestState
import com.ade.domain.PullRequests
import com.ade.domain.RepositoryRef
import com.ade.domain.Task
import com.fasterxml.jackson.annotation.JsonProperty
import java.time.Instant
import org.springframework.core.ParameterizedTypeReference
import org.springframework.http.MediaType
import org.springframework.stereotype.Component
import org.springframework.web.client.RestClient
import tools.jackson.databind.JsonNode

// GitHub REST API로 PR을 찾고, 열고, 읽는다.
@Component
@ConditionalOnWorker
class HttpPullRequests(
    private val gitHubApi: GitHubApi,
    private val commitAuthors: CommitAuthors,
) : PullRequests {

    override fun find(task: Task): String? = find(task.repository, task.branchName)

    override fun find(repository: RepositoryRef, branch: String): String? {
        val found: List<PullRequestJson> = callGitHub {
            val gitHub: RepositoryApi = gitHubApi.open(repository)
            gitHub.rest.get().uri("/pulls?state=all&per_page=1&head={head}", "${gitHub.name.substringBefore('/')}:$branch")
                .exchange { _, response -> response.read(200, object : ParameterizedTypeReference<List<PullRequestJson>>() {}) }
        }
        return found.firstOrNull()?.htmlUrl
    }

    override fun open(task: Task, title: String, body: String): String = open(task.repository, task.branchName, task.baseBranch, title, body)

    override fun open(repository: RepositoryRef, branch: String, baseBranch: String, title: String, body: String): String = gitHubApi.open(repository).rest.post()
        .uri("/pulls")
        .contentType(MediaType.APPLICATION_JSON)
        .body(NewPullRequestJson(title, head = branch, base = baseBranch, body = body))
        .exchange { _, response ->
            if (response.statusCode.value() == 422) throw PullRequestRejectedException(reason(response.bodyTo(JsonNode::class.java)))
            response.read(201, object : ParameterizedTypeReference<PullRequestJson>() {})
        }
        .htmlUrl

    override fun findOpen(repository: RepositoryRef, baseBranch: String): List<OpenPullRequest> = callGitHub {
        gitHubApi.open(repository).rest.getAll("/pulls?state=open&base={base}", object : ParameterizedTypeReference<List<ListedPullRequestJson>>() {}, baseBranch)
    }.map {
        // fork를 지웠으면 head의 저장소가 없다.
        OpenPullRequest(it.number, it.htmlUrl, it.title, it.head.ref, isFromSameRepository = it.head.repo != null && it.head.repo.id == it.base.repo?.id, it.draft ?: false, it.createdAt, it.head.sha, it.base.sha)
    }

    override fun read(repository: RepositoryRef, number: Int): PullRequestSnapshot {
        val found: PullRequestDetailJson = callGitHub {
            gitHubApi.open(repository).rest.get().uri("/pulls/$number")
                .exchange { _, response -> response.read(200, object : ParameterizedTypeReference<PullRequestDetailJson>() {}) }
        }
        val state: PullRequestState = when {
            found.mergedAt != null -> PullRequestState.MERGED
            found.closedAt != null -> PullRequestState.CLOSED
            else -> PullRequestState.OPEN
        }
        return PullRequestSnapshot(
            state, found.head.sha, found.createdAt, found.mergedAt ?: found.closedAt, found.updatedAt,
            conflicted = found.mergeable?.not(),
            isDraft = found.draft ?: false,
            baseBranch = found.base?.ref,
            // behind는 보호 규칙이 최신을 요구할 때만 온다. 뒤처졌는지는 따로 본다(compareToBase). dirty는 충돌이다.
            mergeability = when (found.mergeableState) {
                "clean", "has_hooks", "behind" -> Mergeability.READY
                "blocked", "draft" -> Mergeability.BLOCKED
                "unstable" -> Mergeability.UNSTABLE
                else -> Mergeability.UNKNOWN
            },
            mergeCommit = found.mergeCommitSha.takeIf { state == PullRequestState.MERGED },
            title = found.title.orEmpty(),
            body = found.body.orEmpty(),
            author = found.user?.login,
            isByBot = found.user?.type == "Bot",
            baseSha = found.base?.sha,
            authorId = found.user?.id,
        )
    }

    override fun countPersonCommits(repository: RepositoryRef, number: Int): Int = findCommits(repository, number).count { it.parents.size < 2 && !commitAuthors.isOurs(it.commit.author?.email) }

    // App이 시켜 GitHub가 합친 commit의 글쓴이는 App의 bot이다. 사람이 GitHub의 화면에서 충돌을 풀어도 committer는 GitHub라 글쓴이로 가린다.
    override fun countPersonMerges(repository: RepositoryRef, number: Int): Int =
        findCommits(repository, number).count { it.parents.size >= 2 && it.commit.author?.email.let { email -> !commitAuthors.isOurs(email) && !email.orEmpty().endsWith(BOT_EMAIL) } }

    // GitHub는 PR 하나에 commit을 250개까지만 보여 준다.
    private fun findCommits(repository: RepositoryRef, number: Int): List<CommitJson> {
        val rest: RestClient = gitHubApi.open(repository).rest
        val commits: MutableList<CommitJson> = mutableListOf()
        do {
            val page: List<CommitJson> = rest.get().uri("/pulls/$number/commits?per_page=$PAGE_SIZE&page=${commits.size / PAGE_SIZE + 1}")
                .exchange { _, response -> response.read(200, object : ParameterizedTypeReference<List<CommitJson>>() {}) }
            commits += page
        } while (page.size == PAGE_SIZE)
        return commits
    }

    override fun findFiles(repository: RepositoryRef, number: Int): List<ChangedFile> = callGitHub {
        gitHubApi.open(repository).rest.getAll("/pulls/$number/files", object : ParameterizedTypeReference<List<FileJson>>() {})
    }.map { toChangedFile(it) }

    private fun toChangedFile(file: FileJson) = with(file) { ChangedFile(filename, previousFilename, status == "removed", additions + deletions, patch) }

    // 바뀐 파일은 첫 쪽에 모두 온다.
    override fun findChanges(repository: RepositoryRef, baseBranch: String, headCommit: String): List<ChangedFile> = callGitHub {
        gitHubApi.open(repository).rest.get().uri("/compare/{range}?per_page=1&page=1", "$baseBranch...$headCommit")
            .exchange { _, response -> response.read(200, object : ParameterizedTypeReference<ChangesJson>() {}) }
    }.files.map { toChangedFile(it) }

    // 바뀐 파일은 첫 쪽에만 온다. 필요 없어 둘째 쪽을 읽는다.
    override fun compareToBase(repository: RepositoryRef, baseBranch: String, headCommit: String): BaseComparison {
        val found: ComparisonJson = callGitHub {
            gitHubApi.open(repository).rest.get().uri("/compare/{range}?per_page=1&page=2", "$baseBranch...$headCommit")
                .exchange { _, response -> response.read(200, object : ParameterizedTypeReference<ComparisonJson>() {}) }
        }
        return BaseComparison(found.baseCommit.sha, found.behindBy)
    }

    override fun updateBranch(repository: RepositoryRef, number: Int, headCommit: String): String? = callGitHub {
        gitHubApi.open(repository).rest.put().uri("/pulls/$number/update-branch").contentType(MediaType.APPLICATION_JSON).body(mapOf("expected_head_sha" to headCommit))
            .exchange { _, response -> if (response.statusCode.value() == 202) null else response.refusal() }
    }

    override fun merge(repository: RepositoryRef, number: Int, headCommit: String, method: MergeMethod, title: String, message: String): MergeResult = callGitHub {
        gitHubApi.open(repository).rest.put().uri("/pulls/$number/merge").contentType(MediaType.APPLICATION_JSON)
            .body(mapOf("sha" to headCommit, "merge_method" to method.name.lowercase(), "commit_title" to title, "commit_message" to message))
            .exchange { _, response ->
                when (response.statusCode.value()) {
                    200 -> MergeResult.Merged(response.read(200, object : ParameterizedTypeReference<HeadJson>() {}).sha)
                    409 -> MergeResult.Moved
                    // PR의 commit이 바뀌었으면 409, 기준 branch가 바뀌었으면 405다.
                    else -> response.refusal().let { if (it.startsWith("Base branch was modified")) MergeResult.Moved else MergeResult.Refused(it) }
                }
            }
    }

    override fun close(repository: RepositoryRef, number: Int) {
        callGitHub {
            gitHubApi.open(repository).rest.patch().uri("/pulls/$number").contentType(MediaType.APPLICATION_JSON).body(mapOf("state" to "closed"))
                .exchange { _, response -> response.read(200, object : ParameterizedTypeReference<JsonNode>() {}) }
        }
    }

    // 다시 해도 같은 거절의 이유. 기다리면 풀리는 것이거나 거절이 아니면 예외다.
    private fun RestClient.RequestHeadersSpec.ConvertibleClientHttpResponse.refusal(): String {
        val status: Int = statusCode.value()
        val failure: RuntimeException = failure()
        if (failure is GitHubUnavailableException || status !in REFUSALS) throw failure
        return MESSAGE.find(failure.message.orEmpty())?.groupValues?.get(1)?.take(300) ?: "status $status"
    }

    // 예: {"message":"Validation Failed","errors":[{"message":"No commits between main and ade/task-…"}]}
    // 값이 잘못됐으면 message 없이 {"field":"base","code":"invalid"}처럼 온다.
    private fun reason(error: JsonNode?): String {
        fun text(node: JsonNode, name: String): String = node.path(name).asString("")
        val details: List<String> = error?.path("errors")?.values().orEmpty()
            .map { text(it, "message").ifBlank { "${text(it, "field")} ${text(it, "code")}".trim() } }
            .filter { it.isNotBlank() }
        return details.ifEmpty { listOf(error?.path("message")?.asString("").orEmpty()) }.joinToString(", ").take(300)
    }

    private fun <T : Any> RestClient.RequestHeadersSpec.ConvertibleClientHttpResponse.read(expected: Int, type: ParameterizedTypeReference<T>): T {
        if (statusCode.value() != expected) throw failure()
        return checkNotNull(bodyTo(type)) { "응답이 비어 있다" }
    }

    private class NewPullRequestJson(val title: String, val head: String, val base: String, val body: String)

    private class PullRequestJson(@param:JsonProperty("html_url") val htmlUrl: String)

    private class PullRequestDetailJson(
        val head: HeadJson,
        @param:JsonProperty("created_at") val createdAt: Instant,
        @param:JsonProperty("updated_at") val updatedAt: Instant,
        @param:JsonProperty("merged_at") val mergedAt: Instant?,
        @param:JsonProperty("closed_at") val closedAt: Instant?,
        // 아직 계산하지 않았으면 null이다. 이렇게 읽으면 GitHub가 계산을 시작한다.
        val mergeable: Boolean?,
        @param:JsonProperty("mergeable_state") val mergeableState: String?,
        val draft: Boolean?,
        val base: BranchJson?,
        // 병합하기 전에는 GitHub가 시험 삼아 합친 commit이다.
        @param:JsonProperty("merge_commit_sha") val mergeCommitSha: String?,
        val title: String?,
        val body: String?,
        val user: UserJson?,
    )

    private class ListedPullRequestJson(
        val number: Int,
        @param:JsonProperty("html_url") val htmlUrl: String,
        val title: String,
        val head: BranchJson,
        val base: BranchJson,
        val draft: Boolean?,
        @param:JsonProperty("created_at") val createdAt: Instant,
    )

    private class BranchJson(val ref: String, val repo: RepositoryJson?, val sha: String? = null)

    private class RepositoryJson(val id: Long)

    private class UserJson(val login: String, val type: String?, val id: Long? = null)

    private class FileJson(
        val filename: String,
        @param:JsonProperty("previous_filename") val previousFilename: String?,
        val status: String,
        val additions: Int,
        val deletions: Int,
        // 이미지 같은 파일이거나 너무 크면 없다.
        val patch: String?,
    )

    private class ChangesJson(val files: List<FileJson>)

    private class ComparisonJson(@param:JsonProperty("base_commit") val baseCommit: HeadJson, @param:JsonProperty("behind_by") val behindBy: Int)

    private class HeadJson(val sha: String)

    private class CommitJson(val commit: CommitDetailJson, val parents: List<HeadJson>)

    private class CommitDetailJson(val author: AuthorJson?)

    private class AuthorJson(val email: String?)

    companion object {
        private const val PAGE_SIZE = 100
        private const val BOT_EMAIL = "[bot]${AppCommitAuthors.NO_REPLY_HOST}"
        private val REFUSALS: Set<Int> = setOf(403, 404, 405, 409, 422)
        private val MESSAGE = Regex(""""message"\s*:\s*"([^"]+)"""")
    }
}
