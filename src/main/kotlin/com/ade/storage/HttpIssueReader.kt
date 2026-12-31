package com.ade.storage

import com.ade.ConditionalOnWorker
import com.ade.domain.ApprovedText
import com.ade.domain.GitHubUnavailableException
import com.ade.domain.Issue
import com.ade.domain.IssueAuthor
import com.ade.domain.IssueComment
import com.ade.domain.IssueReader
import com.ade.domain.RepositoryRef
import com.ade.domain.RequestPolicy
import com.ade.domain.TaskId
import com.ade.domain.TaskPreparationException
import com.ade.domain.TriageResult
import com.ade.domain.title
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
    private val gitHub: GitHubApi,
    private val replyRepository: ReplyRepository,
    private val goalRepository: GoalRepository,
    private val issueAssignmentRepository: IssueAssignmentRepository,
    private val filedIssueRepository: FiledIssueRepository,
    private val requestPolicy: RequestPolicy,
) : IssueReader {
    private val log: Logger = LoggerFactory.getLogger(javaClass)

    override fun find(repository: RepositoryRef, number: Int, task: TaskId?): Issue? = try {
        callGitHub { read(gitHub.open(repository).rest, repository, number, task) }
    } catch (e: GitHubUnavailableException) {
        throw e
    } catch (e: RuntimeException) {
        // 댓글이 서버의 답인지 DB와 견준다. DB에 닿지 않은 것이면 기다렸다가 다시 한다(OutageWaiter).
        if (isDatabaseOutage(e)) throw e
        log.error("GitHub 이슈를 읽지 못했다: repo={}, issue={}", repository.name, number, e)
        throw TaskPreparationException("GitHub에서 이슈를 읽지 못했습니다. 토큰의 권한을 확인해 주세요.")
    }

    private fun read(rest: RestClient, repository: RepositoryRef, number: Int, task: TaskId?): Issue? {
        val issue: IssueJson = rest.get("/issues/$number", object : ParameterizedTypeReference<IssueJson>() {})
            ?: return null
        val created: CreatedIssue? = findCreated(repository, number)
        val writer: IssueAuthor = author(issue.user, issue.authorAssociation, isServer = created != null)
        // 승인한 뒤에 고쳤어도 승인할 때의 글로 작업한다.
        val approved: ApprovedText? = task?.let { issueAssignmentRepository.findByTask(it) }?.approved
        val author: IssueAuthor = if (approved == null) writer else IssueAuthor(writer.login, writer.association, writer.id, isApproved = true)
        return Issue(
            number = number,
            title = created?.title ?: approved?.title ?: issue.title,
            body = created?.body ?: approved?.body ?: issue.body.orEmpty(),
            author = author,
            // 쓰지 않을 이슈의 댓글까지 받지 않는다. 공개 저장소에는 누구나 이슈와 댓글을 얼마든지 쓸 수 있다.
            comments = if (author.trusted) comments(rest, repository, number, isCreated = created != null).filter { approved == null || mayFollow(it, writer) } else emptyList(),
            isCreatedByServer = created != null,
            isPullRequest = issue.pullRequest != null,
        )
    }

    // 승인한 글로 하는 작업에는, 승인한 뒤에 작성자가 바꿀 수 있는 글을 넣지 않는다. 작성자의 댓글과, 이슈를 읽고 모델이 이유를 적은 분류 결과와 질문이다. 담당자가 정한 답은 따로 달려 남는다.
    private fun mayFollow(comment: IssueComment, writer: IssueAuthor): Boolean = when {
        comment.author.isServer -> !TriageResult.isReportedIn(comment.body)
        else -> comment.author.login != writer.login
    }

    // 서버가 만들었다고 적어 둔 번호면 그때 적어 둔 글. 프로젝트가 아니면(ade.mode=local) 하나도 없다.
    private fun findCreated(repository: RepositoryRef, number: Int): CreatedIssue? = repository.projectId?.let { project ->
        goalRepository.findIssue(project, number)?.let { CreatedIssue(it.title, it.body) }
            ?: goalRepository.findByIssue(project, number)?.let { CreatedIssue(it.title, it.instruction) }
            // 화면이나 작업에서 등록한 이슈.
            ?: filedIssueRepository.findByNumber(project, number)?.let { CreatedIssue(it.draft.title, it.draft.text) }
    }

    private fun comments(rest: RestClient, repository: RepositoryRef, number: Int, isCreated: Boolean): List<IssueComment> {
        val comments: MutableList<CommentJson> = mutableListOf()
        do {
            val page: List<CommentJson> = rest.get(
                "/issues/$number/comments?per_page=$PAGE_SIZE&page=${comments.size / PAGE_SIZE + 1}",
                object : ParameterizedTypeReference<List<CommentJson>>() {},
            ).orEmpty()
            comments += page
        } while (page.size == PAGE_SIZE)
        return comments.mapNotNull {
            val body: String = it.body.orEmpty()
            val isServer: Boolean = replyRepository.contains(repository, number, body)
            val author: IssueAuthor = author(it.user, it.authorAssociation, isServer)
            if (isCreated && !isServer && !requestPolicy.accepts(author)) null else IssueComment(body, author, it.createdAt)
        }
    }

    // 없거나(404), 지워졌거나(410), 옮겨졌으면(301) null이다.
    private fun <T : Any> RestClient.get(path: String, type: ParameterizedTypeReference<T>): T? =
        get().uri(path).exchange { _, response ->
            when (response.statusCode.value()) {
                200 -> response.bodyTo(type)
                301, 404, 410 -> null
                else -> throw response.failure()
            }
        }

    // 지워진 계정이면 user가 없다.
    private fun author(user: UserJson?, association: String, isServer: Boolean): IssueAuthor = IssueAuthor(user?.login ?: "ghost", association, user?.id, isServer)

    private class CreatedIssue(val title: String, val body: String)

    private class IssueJson(
        val title: String,
        val body: String?,
        val user: UserJson?,
        @param:JsonProperty("author_association") val authorAssociation: String,
        // PR에만 있다.
        @param:JsonProperty("pull_request") val pullRequest: Map<String, Any?>?,
    )

    private class CommentJson(
        val body: String?,
        val user: UserJson?,
        @param:JsonProperty("author_association") val authorAssociation: String,
        @param:JsonProperty("created_at") val createdAt: Instant,
    )

    private class UserJson(val login: String, val id: Long? = null)

    companion object {
        private const val PAGE_SIZE = 100
    }
}
