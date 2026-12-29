package com.ade.storage

import com.ade.domain.CommitAuthor
import com.ade.domain.FixedCredentialProvider
import com.ade.domain.GitHubAppIdentity
import com.ade.domain.GitHubEndpoint
import com.ade.domain.RepositoryRef
import com.ade.domain.readPrivateKey
import java.nio.file.Path
import java.time.Clock
import kotlin.io.path.createDirectory
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class AppCommitAuthorsTest(
    @TempDir temp: Path,
) {
    private val key: Path = temp.resolve("key.pem")
    private val gitHub = FakeGitHubApp(temp.resolve("repositories").createDirectory())
    private val endpoint = GitHubEndpoint(gitHub.url, gitHub.url)
    private val identity = identity(gitHub.slug)
    private val app = HttpGitHubApp(endpoint, identity, Clock.systemUTC())
    private val installation: Long = gitHub.install("octo")
    private val repository: FakeGitHubApp.Repository = gitHub.addRepository(installation, "octo/first", hasGit = false)
    private val ref = RepositoryRef(repository.name)
    private val gitHubApi = GitHubApi(endpoint, FixedCredentialProvider(app.issue(installation, repository.id).value))
    private val authors = AppCommitAuthors(identity, app, gitHubApi)

    private val bot = "${gitHub.slug}[bot]"
    private val email = "${FakeRepository.BOT_ID}+$bot@users.noreply.github.com"

    @AfterEach
    fun stop() = gitHub.close()

    @Test
    @DisplayName("App의 봇 계정을 GitHub에서 한 번만 조회한다")
    fun findsBotOnce() {
        gitHub.requests.clear()

        repeat(2) { assertEquals("$bot $email", authors.find(ref).let { "${it.name} ${it.email}" }) }

        assertEquals(listOf("GET /app 200", "GET /users/$bot 200"), gitHub.requests)
    }

    @Test
    @DisplayName("봇 계정을 조회하지 못하면 예전 작성자를 쓰고, 다음에 다시 조회한다")
    fun fallsBack() {
        listOf("/app", "/users/$bot").forEach { path ->
            listOf(401, 403, 404, 502).forEach { status ->
                answer(path, status)
                assertEquals(CommitAuthor.UNLINKED, authors.find(ref), "$path $status")
            }
        }

        gitHub.intercept = { true }
        assertEquals(email, authors.find(ref).email)
    }

    @Test
    @DisplayName("설정에 적은 App의 이름이 실제와 다르면 그 이름의 봇으로 커밋하지 않는다")
    fun rejectsOtherApp() {
        assertEquals(CommitAuthor.UNLINKED, AppCommitAuthors(identity("other"), app, gitHubApi).find(ref))
    }

    @Test
    @DisplayName("봇 계정과 예전 작성자의 커밋만 서버의 것으로 본다. GitHub를 호출하지 않는다")
    fun recognizes() {
        gitHub.requests.clear()

        listOf(email, "ade@localhost").forEach { assertTrue(authors.isOurs(it), it) }
        listOf(null, "", "octo@example.com", "1+other-$bot@users.noreply.github.com", "1+other[bot]@users.noreply.github.com", "$bot@users.noreply.github.com", "1+${gitHub.slug}@users.noreply.github.com", "$email.example.com")
            .forEach { assertFalse(authors.isOurs(it), "$it") }
        assertEquals(emptyList<String>(), gitHub.requests)
    }

    private fun identity(slug: String) = GitHubAppIdentity(gitHub.appId, readPrivateKey(gitHub.writePrivateKey(key)), slug)

    private fun answer(path: String, status: Int) {
        gitHub.intercept = { exchange -> (exchange.requestURI.path != path).also { if (!it) exchange.sendResponseHeaders(status, -1) } }
    }
}
