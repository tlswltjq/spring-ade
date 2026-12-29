package com.ade.storage

import com.ade.ConditionalOnAppMode
import com.ade.ConditionalOnWorker
import com.ade.domain.CommitAuthor
import com.ade.domain.CommitAuthors
import com.ade.domain.GitHubApp
import com.ade.domain.GitHubAppIdentity
import com.ade.domain.RepositoryRef
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Component

// GitHub App의 봇 계정으로 커밋한다. 봇 계정은 서버를 켠 뒤 처음 커밋할 때 조회하고, 찾으면 계속 쓴다.
@Component
@ConditionalOnAppMode
@ConditionalOnWorker
class AppCommitAuthors(
    identity: GitHubAppIdentity,
    private val gitHubApp: GitHubApp,
    private val gitHubApi: GitHubApi,
) : CommitAuthors {
    private val log: Logger = LoggerFactory.getLogger(javaClass)
    private val slug: String = identity.slug.orEmpty()
    private val login: String = "$slug[bot]"

    // https://docs.github.com/en/account-and-profile/reference/email-addresses-reference
    private val email = Regex("\\d+${Regex.escape("+$login$NO_REPLY_HOST")}")

    @Volatile
    private var found: CommitAuthor? = null

    // 작성자를 표시하지 못한다고 완성된 작업의 푸시를 미루거나 실패로 처리하지 않는다. 다음에 커밋할 때 다시 조회한다.
    override fun find(repository: RepositoryRef): CommitAuthor = found ?: try {
        CommitAuthor(login, "${readId(repository)}+$login$NO_REPLY_HOST").also { found = it }
    } catch (e: RuntimeException) {
        log.warn("GitHub App의 봇 계정을 찾지 못해 이번에는 {}로 커밋한다", CommitAuthor.UNLINKED.email, e)
        CommitAuthor.UNLINKED
    }

    override fun isOurs(email: String?): Boolean = email != null && (email == CommitAuthor.UNLINKED.email || this.email.matches(email))

    private fun readId(repository: RepositoryRef): Long {
        // 설정에 다른 App의 이름을 적었으면 그 App의 커밋으로 표시된다. App의 이름을 바꿨을 때도 설정을 고칠 때까지는 다르다.
        val actual: String = gitHubApp.readSlug()
        check(actual == slug) { "ade.app.slug($slug)가 GitHub App의 이름($actual)과 다르다" }
        val id: Long = callGitHub {
            gitHubApi.openSite(repository).get().uri("/users/{login}", login).exchange { _, response ->
                if (response.statusCode.value() != 200) throw response.failure()
                response.json().path("id").asLong(0)
            }
        }
        check(id > 0) { "GitHub가 ${login}의 id를 알려 주지 않았다" }
        return id
    }

    companion object {
        const val NO_REPLY_HOST = "@users.noreply.github.com"
    }
}
