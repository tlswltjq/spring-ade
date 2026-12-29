package com.ade.storage

import com.ade.domain.CommitAuthor
import com.ade.domain.FixedCredentialProvider
import com.ade.domain.GitHubAppIdentity
import com.ade.domain.GitHubEndpoint
import com.ade.domain.GitHubUnavailableException
import com.ade.domain.RepositoryRef
import com.ade.domain.readPrivateKey
import java.nio.file.Path
import java.time.Clock
import kotlin.io.path.createDirectory
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class AppCommitAuthorsTest(
    @TempDir temp: Path,
) {
    private val gitHub = FakeGitHubApp(temp.resolve("repositories").createDirectory())
    private val endpoint = GitHubEndpoint(gitHub.url, gitHub.url)
    private val app = HttpGitHubApp(endpoint, GitHubAppIdentity(gitHub.appId, readPrivateKey(gitHub.writePrivateKey(temp.resolve("key.pem")))), Clock.systemUTC())
    private val installation: Long = gitHub.install("octo")
    private val repository: FakeGitHubApp.Repository = gitHub.addRepository(installation, "octo/first", hasGit = false)
    private val ref = RepositoryRef(repository.name)
    private val authors = AppCommitAuthors(app, GitHubApi(endpoint, FixedCredentialProvider(app.issue(installation, repository.id).value)))

    private val bot = "${gitHub.slug}[bot]"
    private val email = "${FakeRepository.BOT_ID}+$bot@users.noreply.github.com"

    @AfterEach
    fun stop() = gitHub.close()

    @Test
    @DisplayName("App의 봇 계정을 GitHub에서 한 번만 조회하고, 예전 작성자의 커밋도 서버의 것으로 본다")
    fun findsBotOnce() {
        gitHub.requests.clear()

        repeat(2) { assertEquals("$bot $email", authors.find(ref).let { "${it.name} ${it.email}" }) }

        assertEquals(setOf("ade@localhost", email), authors.findEmails(ref))
        assertEquals(listOf("GET /app 200", "GET /users/$bot 200"), gitHub.requests)
    }

    @Test
    @DisplayName("GitHub에 연결할 수 없으면 다시 시도하게 하고, 봇 계정을 찾지 못하면 예전 작성자를 쓴다. 다음에는 다시 조회한다")
    fun retries() {
        listOf("/app", "/users/$bot").forEach { path ->
            answer(path, 502)
            assertThrows(GitHubUnavailableException::class.java, { authors.find(ref) }, path)
            listOf(401, 404).forEach { status ->
                answer(path, status)
                assertEquals(CommitAuthor.UNLINKED, authors.find(ref), "$path $status")
            }
        }

        gitHub.intercept = { true }
        assertEquals(email, authors.find(ref).email)
    }

    private fun answer(path: String, status: Int) {
        gitHub.intercept = { exchange -> (exchange.requestURI.path != path).also { if (!it) exchange.sendResponseHeaders(status, -1) } }
    }
}
