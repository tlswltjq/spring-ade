package com.ade.storage

import com.ade.ConditionalOnAppMode
import com.ade.domain.GitHubAppIdentity
import com.ade.domain.GitHubUnavailableException
import com.ade.domain.GoalIssues
import com.ade.domain.IssueRefusedException
import com.ade.domain.RepositoryAccessLostException
import com.ade.domain.RepositoryRef
import com.fasterxml.jackson.annotation.JsonProperty
import java.time.Duration
import java.time.Instant
import java.time.temporal.ChronoUnit
import org.springframework.beans.factory.ObjectProvider
import org.springframework.core.ParameterizedTypeReference
import org.springframework.http.MediaType
import org.springframework.stereotype.Component
import org.springframework.web.client.RestClient

// GitHub REST API로 Goal의 이슈를 만들고, 찾고, 닫는다.
// 확실한 거절이 아니면 모두 GitHubUnavailableException이다. 만들었는데 만들지 않은 줄 알면 이슈가 둘이 된다.
@Component
@ConditionalOnAppMode
class HttpGoalIssues(
    // worker를 끈 서버에는 없다. 그래도 Goal의 화면은 열려야 한다.
    private val gitHub: ObjectProvider<GitHubApi>,
    private val identity: GitHubAppIdentity,
) : GoalIssues {
    override fun create(repository: RepositoryRef, title: String, body: String): Int = write(repository) { rest ->
        rest.post().uri("/issues").contentType(MediaType.APPLICATION_JSON).body(mapOf("title" to title, "body" to body)).exchange { _, response ->
            if (response.statusCode.value() != 201) throw response.refusal()
            checkNotNull(response.bodyTo(CreatedIssueJson::class.java)) { "응답이 비어 있다" }.number
        }
    }

    // 표시는 만든 뒤에 누구나 볼 수 있다. 남이 베껴 적은 이슈를 서버의 것으로 알지 않도록 이 App이 그때 만든 것만 본다.
    override fun findByMark(repository: RepositoryRef, mark: String, since: Instant): Int? {
        val from: Instant = since.minus(CLOCK_SKEW).truncatedTo(ChronoUnit.SECONDS)
        val found: List<IssueJson> = read(repository) { it.getAll("/issues?state=all&since=$from&sort=created&direction=asc", LIST) }
        return found.filter { it.pullRequest == null && it.body.orEmpty().startsWith(mark) && !it.createdAt.isBefore(from) && isOwn(it) }.minOfOrNull { it.number }
    }

    override fun close(repository: RepositoryRef, number: Int, done: Boolean) = write(repository) { rest ->
        rest.patch().uri("/issues/$number").contentType(MediaType.APPLICATION_JSON).body(mapOf("state" to "closed", "state_reason" to if (done) "completed" else "not_planned")).exchange { _, response ->
            // 지웠거나 다른 저장소로 옮겼으면 닫을 것이 없다.
            if (response.statusCode.value() !in setOf(200, 301, 404, 410)) throw response.refusal()
            // 닫은 것으로 적으면 다시 보지 않는다. GitHub의 답이 아닌 200(예: 중간의 proxy가 준 HTML)이면 읽다가 실패해 나중에 다시 한다.
            if (response.statusCode.value() == 200) check(response.bodyTo(ClosedIssueJson::class.java)?.state == "closed") { "이슈를 닫았다는 답이 아니다" }
        }
    }

    // App으로 만든 이슈의 글쓴이는 App의 bot이다. 사람은 bot으로 글을 쓸 수 없다. App의 이름은 바뀔 수 있어 id로 견준다. App을 알려 주지 않은 답이면 bot인지만 본다.
    private fun isOwn(issue: IssueJson): Boolean = issue.user?.type == "Bot" && (issue.app == null || issue.app.id == identity.id)

    private fun <T> read(repository: RepositoryRef, action: (RestClient) -> T): T {
        val api: GitHubApi = gitHub.ifAvailable ?: throw GitHubUnavailableException("GitHub를 쓰지 않는 서버다")
        return try {
            callGitHub { action(api.open(repository).rest) }
        } catch (e: GitHubUnavailableException) {
            throw e
        } catch (e: IssueRefusedException) {
            throw e
        } catch (e: RuntimeException) {
            throw GitHubUnavailableException(e.toString(), cause = e)
        }
    }

    // token을 받지 못한 것은 요청을 보내기 전이라 확실한 거절이다.
    private fun <T> write(repository: RepositoryRef, action: (RestClient) -> T): T = try {
        read(repository, action)
    } catch (e: GitHubUnavailableException) {
        throw (e.cause as? RepositoryAccessLostException)?.let { IssueRefusedException(it.reason) } ?: e
    }

    private fun RestClient.RequestHeadersSpec.ConvertibleClientHttpResponse.refusal(): RuntimeException {
        val status: Int = statusCode.value()
        val failure: RuntimeException = failure()
        val reason: String = REFUSALS[status]?.takeIf { failure !is GitHubUnavailableException } ?: return failure
        val message: String = MESSAGE.find(failure.message.orEmpty())?.groupValues?.get(1)?.take(200) ?: "status $status"
        return IssueRefusedException("$reason (GitHub의 답: $message)")
    }

    private class CreatedIssueJson(val number: Int)

    private class ClosedIssueJson(val state: String?)

    private class IssueJson(
        val number: Int,
        val body: String?,
        // 지워진 계정이면 없다.
        val user: UserJson?,
        @param:JsonProperty("created_at") val createdAt: Instant,
        // PR에만 있다.
        @param:JsonProperty("pull_request") val pullRequest: Map<String, Any?>?,
        @param:JsonProperty("performed_via_github_app") val app: AppJson?,
    )

    private class UserJson(val type: String?)

    private class AppJson(val id: Long)

    companion object {
        private val LIST = object : ParameterizedTypeReference<List<IssueJson>>() {}

        // 이 컴퓨터와 GitHub의 시계가 다를 수 있는 만큼. 이보다 더 어긋나면 GitHub가 App의 증명을 받지 않는다(HttpGitHubApp).
        private val CLOCK_SKEW: Duration = Duration.ofMinutes(10)

        // 다시 보내도 같은 답과 그 까닭. 401은 token이 끝난 것이라 들지 않는다.
        private val REFUSALS: Map<Int, String> = mapOf(
            400 to "GitHub가 이슈의 내용을 받아들이지 않았습니다.",
            403 to "이 저장소에 이슈를 쓸 수 없습니다. App의 권한과 저장소를 보관했는지 확인해 주세요.",
            404 to "GitHub에서 저장소를 볼 수 없습니다. App의 설치와 권한을 확인해 주세요.",
            410 to "저장소가 이슈를 쓰지 않습니다. 저장소의 설정에서 Issues를 켜 주세요.",
            422 to "GitHub가 이슈의 내용을 받아들이지 않았습니다.",
        )
        private val MESSAGE = Regex(""""message"\s*:\s*"([^"]+)"""")
    }
}
