package com.ade.storage

import com.ade.domain.GitHubAppIdentity
import com.ade.domain.GitHubEndpoint
import com.ade.domain.GitHubInstallation
import com.ade.domain.GitHubUnavailableException
import com.ade.domain.InstallationStatus
import com.ade.domain.InstallationToken
import com.ade.domain.LoginExpiredException
import com.ade.domain.RepositoryAccessLostException
import com.ade.domain.UserToken
import com.ade.domain.readPrivateKey
import com.sun.net.httpserver.HttpExchange
import java.nio.file.Path
import java.security.KeyPairGenerator
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.temporal.ChronoUnit
import kotlin.io.path.createDirectory
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class HttpGitHubAppTest(
    @TempDir temp: Path,
) {
    private val gitHub = FakeGitHubApp(temp.resolve("repositories").createDirectory())
    private val identity = GitHubAppIdentity(gitHub.appId, readPrivateKey(gitHub.writePrivateKey(temp.resolve("key.pem"))), gitHub.slug)
    private val endpoint = GitHubEndpoint(gitHub.url, gitHub.url)
    private val app = HttpGitHubApp(endpoint, identity, Clock.systemUTC())
    private val users = HttpUserGitHub(endpoint)

    @AfterEach
    fun stop() = gitHub.close()

    @Test
    @DisplayName("설치와 저장소의 목록을 끝까지 읽는다")
    fun readsAllPages() {
        val installations: List<Long> = List(201) { gitHub.install("account-$it") }
        gitHub.suspend(installations[200])
        repeat(100) { gitHub.addRepository(installations[0], "account-0/repo-$it", hasGit = false) }
        val last: Long = gitHub.addRepository(installations[0], "account-0/last", hasGit = false).id
        val user: Long = gitHub.addUser("someone", admin = setOf(last), visible = List(100) { gitHub.addRepository(installations[1], "account-1/repo-$it", hasGit = false).id }.toSet())
        val token = UserToken(gitHub.createUserToken(user))

        val found: List<GitHubInstallation> = app.findInstallations()

        assertEquals(installations, found.map { it.id })
        assertEquals("account-0" to "write", found[0].accountLogin to found[0].permissions["contents"])
        assertEquals(listOf(InstallationStatus.ACTIVE, InstallationStatus.SUSPENDED), listOf(found[0].status, found[200].status))
        assertEquals(101, app.findRepositories(installations[0]).size)
        assertEquals(listOf(last to true), users.findRepositories(token, installations[0])?.map { it.repository.id to it.isAdmin })
        assertEquals(100, users.findRepositories(token, installations[1])?.count { !it.isAdmin })
        assertEquals(installations.take(2), users.findInstallations(token).map { it.id })
    }

    @Test
    @DisplayName("지운 설치는 없다고 하고, 멈춘 설치의 저장소는 읽지 못한다")
    fun tellsState() {
        val installation: Long = gitHub.install("octo")
        assertEquals("octo", app.findInstallation(installation)?.accountLogin)

        gitHub.suspend(installation)
        assertEquals(InstallationStatus.SUSPENDED, app.findInstallation(installation)?.status)
        assertThrows(IllegalStateException::class.java) { app.findRepositories(installation) }

        gitHub.uninstall(installation)
        assertNull(app.findInstallation(installation))
    }

    @Test
    @DisplayName("목록을 읽는 사이에 저장소가 바뀌어 하나라도 빠졌으면 읽지 못한 것으로 한다")
    fun rejectsPartialList() {
        val installation: Long = gitHub.install("octo")
        val ids: List<Long> = List(150) { gitHub.addRepository(installation, "octo/repo-$it", hasGit = false).id }
        // 첫 쪽을 읽은 뒤 앞의 것이 빠지면 둘째 쪽의 첫 저장소를 건너뛴다.
        gitHub.intercept = { exchange ->
            if ("page=2" in exchange.requestURI.query.orEmpty()) gitHub.removeFromInstallation(ids[0])
            true
        }

        assertThrows(GitHubUnavailableException::class.java) { app.findRepositories(installation) }
    }

    @Test
    fun checksTokenOnlyRequestsChecks() {
        val installation = gitHub.install("octo")
        val repository = gitHub.addRepository(installation, "octo/first", hasGit = false).id
        val failure = assertThrows(IllegalStateException::class.java) { app.issue(installation, repository, checks = true) }
        assertTrue(failure.message.orEmpty().contains("Checks"))
        app.issue(installation, repository)
        gitHub.grantChecks(installation)
        gitHub.withoutPermission(installation, "contents")
        app.issue(installation, repository, checks = true)
        assertThrows(RepositoryAccessLostException::class.java) { app.issue(installation, repository) }
    }

    @Test
    @DisplayName("token은 저장소 하나와 필요한 권한만 받고, 끝나는 때는 GitHub가 준 것을 따른다")
    fun issuesNarrowToken() {
        val installation: Long = gitHub.install("octo")
        val repository: Long = gitHub.addRepository(installation, "octo/first", hasGit = false).id
        gitHub.addRepository(installation, "octo/second", hasGit = false)
        gitHub.tokenLifetime = Duration.ofMinutes(7)

        val token: InstallationToken = app.issue(installation, repository)

        assertTrue(Duration.between(Instant.now(), token.expiresAt) in Duration.ofMinutes(6)..Duration.ofMinutes(7))
        assertFalse(token.value in token.toString())
        fun status(name: String): Int = anonymousRestClient().get().uri("${gitHub.url}/repos/octo/$name/issues").headers { it.setBearerAuth(token.value) }.exchange { _, response -> response.statusCode.value() }
        assertEquals(200 to 404, status("first") to status("second"))
    }

    @Test
    @DisplayName("설치나 저장소를 쓸 수 없으면 잃은 것으로, 잠시 답하지 못하면 기다릴 것으로 알린다")
    fun tellsLossFromOutage() {
        val installation: Long = gitHub.install("octo")
        val repository: Long = gitHub.addRepository(installation, "octo/first", hasGit = false).id
        fun lost() = assertThrows(RepositoryAccessLostException::class.java) { app.issue(installation, repository) }
        fun unavailable() = assertThrows(GitHubUnavailableException::class.java) { app.issue(installation, repository) }

        listOf(500, 429).forEach { status -> answer(status).also { unavailable() } }
        answer(403, "retry-after" to "60")
        assertEquals(Duration.ofMinutes(1), unavailable().retryAfter)
        answer(403, "x-ratelimit-remaining" to "0")
        unavailable()
        gitHub.intercept = { exchange -> false.also { exchange.close() } }
        unavailable()
        gitHub.intercept = { true }

        gitHub.suspend(installation)
        lost()
        gitHub.unsuspend(installation)
        gitHub.removeFromInstallation(repository)
        lost()
        gitHub.uninstall(installation)
        lost()
        // 다른 App의 key다. 저장소의 권한과는 상관없다.
        val stranger = HttpGitHubApp(endpoint, GitHubAppIdentity(gitHub.appId, KeyPairGenerator.getInstance("RSA").generateKeyPair().private, gitHub.slug), Clock.systemUTC())
        assertThrows(GitHubUnavailableException::class.java) { stranger.issue(installation, repository) }
        assertThrows(IllegalStateException::class.java) { stranger.findInstallation(installation) }
    }

    @Test
    @DisplayName("이 컴퓨터의 시계가 1분쯤 빠르거나 늦어도 GitHub가 받아들인다")
    fun toleratesClockSkew() {
        gitHub.install("octo")

        listOf(-55L, 55L).forEach { seconds ->
            assertEquals(1, HttpGitHubApp(endpoint, identity, Clock.offset(Clock.systemUTC(), Duration.ofSeconds(seconds))).findInstallations().size)
        }
        assertThrows(IllegalStateException::class.java) { HttpGitHubApp(endpoint, identity, Clock.offset(Clock.systemUTC(), Duration.of(5, ChronoUnit.MINUTES))).findInstallations() }
    }

    @Test
    @DisplayName("다른 곳으로 가라는 답은 따라가지 않는다. token을 그곳에 보내지 않는다")
    fun ignoresRedirect() {
        gitHub.install("octo")
        val user = UserToken(gitHub.createUserToken(gitHub.addUser("octo")))
        val paths: MutableList<String> = mutableListOf()
        gitHub.intercept = { exchange ->
            paths += exchange.requestURI.path
            exchange.responseHeaders.add("Location", "${gitHub.url}/stolen")
            exchange.sendResponseHeaders(302, -1)
            false
        }

        assertThrows(IllegalStateException::class.java) { app.findInstallations() }
        assertThrows(IllegalStateException::class.java) { users.findInstallations(user) }
        assertEquals(listOf("/app/installations", "/user/installations"), paths)
    }

    @Test
    @DisplayName("사용자의 token이 거절당하면 다시 로그인하게 하고, 볼 수 없는 설치는 없다고 한다")
    fun tellsLoginExpired() {
        val installation: Long = gitHub.install("octo")
        val repository: Long = gitHub.addRepository(installation, "octo/first", hasGit = false).id
        val owner = UserToken(gitHub.createUserToken(gitHub.addUser("owner", admin = setOf(repository))))
        val stranger: Long = gitHub.addUser("stranger")
        val token = UserToken(gitHub.createUserToken(stranger))

        assertEquals(1, users.findRepositories(owner, installation)?.size)
        assertEquals(emptyList<GitHubInstallation>(), users.findInstallations(token))
        assertNull(users.findRepositories(token, installation))
        answer(403, "x-ratelimit-remaining" to "0")
        assertThrows(GitHubUnavailableException::class.java) { users.findRepositories(token, installation) }

        gitHub.intercept = { true }
        gitHub.revokeUserTokens(stranger)
        assertThrows(LoginExpiredException::class.java) { users.findInstallations(token) }
        assertThrows(LoginExpiredException::class.java) { users.findRepositories(token, installation) }
    }

    private fun answer(status: Int, vararg headers: Pair<String, String>) {
        gitHub.intercept = { exchange: HttpExchange ->
            headers.forEach { (name, value) -> exchange.responseHeaders.add(name, value) }
            exchange.sendResponseHeaders(status, -1)
            false
        }
    }
}
