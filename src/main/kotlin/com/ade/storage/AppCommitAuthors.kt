package com.ade.storage

import com.ade.ConditionalOnAppMode
import com.ade.ConditionalOnWorker
import com.ade.domain.CommitAuthor
import com.ade.domain.CommitAuthors
import com.ade.domain.GitHubApp
import com.ade.domain.GitHubUnavailableException
import com.ade.domain.RepositoryRef
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Component

// GitHub App의 봇 계정으로 커밋한다. 이름과 숫자 id는 바뀌지 않는 것으로 보고, 서버를 켠 뒤 처음 한 번만 조회한다.
@Component
@ConditionalOnAppMode
@ConditionalOnWorker
class AppCommitAuthors(
    private val gitHubApp: GitHubApp,
    private val gitHubApi: GitHubApi,
) : CommitAuthors {
    private val log: Logger = LoggerFactory.getLogger(javaClass)

    @Volatile
    private var found: CommitAuthor? = null

    override fun find(repository: RepositoryRef): CommitAuthor = found ?: try {
        read(repository).also { found = it }
    } catch (e: GitHubUnavailableException) {
        // 푸시도 할 수 없는 때다. 호출한 쪽이 기다렸다가 다시 시도한다.
        throw e
    } catch (e: RuntimeException) {
        // 작성자를 표시하지 못한다고 완성된 작업을 버리지 않는다. 다음 커밋에서 다시 조회한다.
        log.warn("GitHub App의 봇 계정을 찾지 못해 {}로 커밋한다", CommitAuthor.UNLINKED.email, e)
        CommitAuthor.UNLINKED
    }

    // https://docs.github.com/en/account-and-profile/reference/email-addresses-reference
    private fun read(repository: RepositoryRef): CommitAuthor {
        // 설정의 slug는 쓰지 않는다. 잘못 적었으면 다른 App의 커밋으로 표시된다.
        val login = "${gitHubApp.readSlug()}[bot]"
        val id: Long = callGitHub {
            gitHubApi.openSite(repository).get().uri("/users/{login}", login).exchange { _, response ->
                if (response.statusCode.value() != 200) throw response.failure()
                response.json().path("id").asLong(0)
            }
        }
        check(id > 0) { "GitHub가 ${login}의 id를 알려 주지 않았다" }
        return CommitAuthor(login, "$id+$login$NO_REPLY_HOST")
    }

    companion object {
        const val NO_REPLY_HOST = "@users.noreply.github.com"
    }
}
