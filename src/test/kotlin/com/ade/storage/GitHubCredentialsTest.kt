package com.ade.storage

import com.ade.GitHttpServer
import com.ade.domain.GitHubAccess
import com.ade.domain.GitHubCredentialProvider
import com.ade.domain.GitHubEndpoint
import com.ade.domain.ProjectId
import com.ade.domain.PullRequestState
import com.ade.domain.RepositoryRef
import com.ade.domain.ResourceCredentials
import com.ade.domain.Task
import com.ade.domain.TaskId
import com.ade.domain.TaskPreparationException
import com.ade.domain.TaskStatus
import com.ade.domain.Workspace
import com.ade.domain.WorkspaceRoot
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.time.Instant
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.io.path.exists
import kotlin.io.path.readText
import kotlin.io.path.writeText
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.springframework.web.client.ResourceAccessException

// 저장소마다 자기 token으로 GitHub를 부르는지, 진짜 HTTP와 git으로 본다.
class GitHubCredentialsTest(
    @param:TempDir private val temp: Path,
) {
    private val credentials = FakeCredentials()
    private val requests: MutableList<String> = CopyOnWriteArrayList()

    // 저장소의 이름마다 GitHub가 받는 token.
    private val accepted: MutableMap<String, String> = ConcurrentHashMap()

    private val api: HttpServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
    private val gitServer = GitHttpServer(temp.resolve("remote"))
    private val endpoint = GitHubEndpoint("http://127.0.0.1:${api.address.port}", gitServer.url)
    private val gitHubApi = GitHubApi(endpoint, credentials)
    private val clones = GitClones(endpoint, credentials, WorkspaceRoot(temp.resolve("ade")))
    private val workspaces = GitWorkspaceManager(clones, ResourceCredentials(emptyMap()), UNLINKED_AUTHORS, WorkspaceRoot(temp.resolve("ade")))
    private val git = CommandLine("git", Duration.ofMinutes(1))

    init {
        api.createContext("/repos/") { exchange -> exchange.use { answerApi(it) } }
        api.start()
        gitServer.intercept = { exchange -> authorize(exchange, exchange.requestURI.path.removePrefix("/").substringBefore(".git")) }
    }

    @AfterEach
    fun stop() {
        api.stop(0)
        gitServer.close()
    }

    @Test
    @DisplayName("저장소마다 자기 token으로만 REST, clone, fetch, push를 한다")
    fun usesOwnToken() {
        listOf(FIRST, SECOND).forEach { repository ->
            createRemote(repository.name)
            register(repository, "token-of-${repository.name.substringAfter('/')}")
        }

        listOf(FIRST, SECOND).forEach { repository ->
            HttpPullRequests(gitHubApi, UNLINKED_AUTHORS).read(repository, 1)
            val task: Task = task("tsk_${repository.name.substringAfter('/')}", repository)
            val workspace: Workspace = workspaces.prepare(task)
            workspace.directory.resolve("file.txt").writeText("${repository.name}을 고친다")
            workspaces.push(task, "고친다")
            assertEquals("${repository.name}을 고친다", git.run(remote(repository.name), "show", "${task.branchName}:file.txt"))
        }

        assertEquals(emptyList<String>(), requests.filter { it.endsWith("401") })
        // token은 clone과 작업 공간의 어디에도 남지 않는다.
        val secrets: List<String> = listOf("token-of", "Authorization") + listOf(FIRST, SECOND).map { basic(credentials.access(it).token) }
        val leaked: List<Path> = Files.walk(temp.resolve("ade")).use { files -> files.filter { Files.isRegularFile(it) && it.containsAny(secrets) }.toList() }
        assertEquals(emptyList<Path>(), leaked)
    }

    @Test
    @DisplayName("저장소 하나의 token을 GitHub가 거절해도 다른 저장소는 그대로 된다")
    fun isolatesRejected() {
        listOf(FIRST, SECOND).forEach { createRemote(it.name) }
        register(FIRST, "token-first")
        register(SECOND, "token-second")
        accepted[FIRST.name] = "another"

        assertThrows(IllegalStateException::class.java) { HttpPullRequests(gitHubApi, UNLINKED_AUTHORS).read(FIRST, 1) }
        assertThrows(TaskPreparationException::class.java) { workspaces.prepare(task("tsk_1", FIRST)) }

        assertEquals(PullRequestState.OPEN, HttpPullRequests(gitHubApi, UNLINKED_AUTHORS).read(SECOND, 1).state)
        assertTrue(workspaces.prepare(task("tsk_2", SECOND)).directory.resolve("file.txt").exists())
    }

    @Test
    @DisplayName("GitHub가 token을 거절하면 새것을 받아 읽는 요청은 한 번 더 하고, 쓰는 요청은 나중에 다시 하게 한다")
    fun replacesRejected() {
        register(FIRST, "old", "new")
        accepted[FIRST.name] = "new"
        assertEquals(PullRequestState.OPEN, HttpPullRequests(gitHubApi, UNLINKED_AUTHORS).read(FIRST, 1).state)
        assertEquals(listOf("GET octo/first 401", "GET octo/first 200"), requests)

        requests.clear()
        register(FIRST, "old", "new")
        assertThrows(ResourceAccessException::class.java) { HttpPullRequests(gitHubApi, UNLINKED_AUTHORS).open(task("tsk_1", FIRST), "제목", "본문") }
        assertEquals(listOf("POST octo/first 401"), requests)
        assertEquals("new", credentials.access(FIRST).token)

        // 새 token도 거절당하면 그만둔다.
        requests.clear()
        register(FIRST, "old", "older", "oldest")
        assertThrows(IllegalStateException::class.java) { HttpPullRequests(gitHubApi, UNLINKED_AUTHORS).read(FIRST, 1) }
        assertEquals(listOf("GET octo/first 401", "GET octo/first 401"), requests)
    }

    @Test
    @DisplayName("git에서 token을 거절당해도 새것으로 한 번 더 한다")
    fun replacesRejectedByGit() {
        createRemote(FIRST.name)
        register(FIRST, "old", "new")
        accepted[FIRST.name] = "new"

        assertTrue(workspaces.prepare(task("tsk_1", FIRST)).directory.resolve("file.txt").exists())
    }

    @Test
    @DisplayName("이 컴퓨터의 git이 파일을 꺼내면서 GitHub에 연결하면(git-lfs) 그 저장소의 token을 준다")
    fun logsInWhileCheckingOut() {
        createRemote(FIRST.name, attributes = "file.txt filter=probe")
        register(FIRST, "token")
        clones.fetch(FIRST, "main")
        // filter는 agent가 아니라 이 컴퓨터의 설정에만 있다.
        val seen: Path = temp.resolve("seen")
        git.run(clones.path(FIRST), "config", "filter.probe.smudge", "sh -c 'env > $seen; cat'")

        workspaces.prepare(task("tsk_1", FIRST))

        assertTrue(basic("token") in seen.readText())
    }

    @Test
    @DisplayName("프로젝트로 등록한 저장소는 이름이 바뀌어도 같은 clone을 쓰고, 옛 이름에는 연결하지 않는다")
    fun followsRename() {
        val project = RepositoryRef("octo/first", ProjectId("prj_1"))
        createRemote("octo/first")
        register(project, "token")
        clones.fetch(project, "main")
        assertTrue(temp.resolve("ade/projects/prj_1/.git").exists())

        Files.move(remote("octo/first"), remote("octo/renamed"))
        requests.clear()
        credentials.names[project] = "octo/renamed"
        accepted["octo/renamed"] = "token"

        clones.fetch(project, "main")

        assertTrue(requests.isNotEmpty() && requests.all { "octo/renamed" in it }, requests.toString())
        assertFalse(temp.resolve("ade/repos/octo/first").exists())
    }

    private fun register(repository: RepositoryRef, vararg tokens: String) {
        credentials.tokens[repository] = CopyOnWriteArrayList(tokens.toList())
        accepted.putIfAbsent(repository.name, tokens.first())
    }

    private fun remote(name: String): Path = temp.resolve("remote/$name.git")

    private fun createRemote(name: String, attributes: String? = null) {
        val source: Path = Files.createDirectories(temp.resolve("source/$name"))
        git.run(source, "init", "--quiet", "--initial-branch=main")
        source.resolve("file.txt").writeText("$name\n")
        attributes?.let { source.resolve(".gitattributes").writeText(it) }
        git.run(source, "add", "-A")
        git.run(source, "-c", "user.name=test", "-c", "user.email=test@example.com", "commit", "--quiet", "-m", "first")
        Files.createDirectories(remote(name).parent)
        git.run(source, "clone", "--quiet", "--bare", "$source", "${remote(name)}")
    }

    private fun answerApi(exchange: HttpExchange) {
        val name: String = exchange.requestURI.path.split("/").subList(2, 4).joinToString("/")
        if (!authorize(exchange, name)) return
        val body: ByteArray = """{"state":"open","head":{"sha":"c1"},"created_at":"2026-01-01T00:00:00Z","updated_at":"2026-01-01T00:00:00Z"}""".toByteArray()
        exchange.responseHeaders.add("Content-Type", "application/json")
        exchange.sendResponseHeaders(200, body.size.toLong())
        exchange.responseBody.use { it.write(body) }
    }

    // GitHub처럼, 그 저장소의 token이 아니면 401로 거절한다. git은 token을 Basic으로 보낸다.
    private fun authorize(exchange: HttpExchange, name: String): Boolean {
        val header: String = exchange.requestHeaders.getFirst("Authorization").orEmpty()
        val token: String = if (header.startsWith("Basic ")) String(Base64.getDecoder().decode(header.removePrefix("Basic "))).substringAfter(':') else header.removePrefix("Bearer ")
        val isAccepted: Boolean = token == accepted[name]
        requests += "${exchange.requestMethod} $name ${if (isAccepted) 200 else 401}"
        if (!isAccepted) {
            exchange.responseHeaders.add("WWW-Authenticate", "Basic realm=\"GitHub\"")
            exchange.sendResponseHeaders(401, -1)
        }
        return isAccepted
    }

    private fun basic(token: String): String = Base64.getEncoder().encodeToString("x-access-token:$token".toByteArray())

    private fun Path.containsAny(texts: List<String>): Boolean = readText(Charsets.ISO_8859_1).let { content -> texts.any { it in content } }

    private fun HttpExchange.use(action: (HttpExchange) -> Unit) = try {
        action(this)
    } finally {
        close()
    }

    private fun task(id: String, repository: RepositoryRef): Task =
        Task(TaskId(id), repository.name, 1, null, null, "agent", "main", TaskStatus.RUNNING, false, null, null, Instant.EPOCH, Instant.EPOCH)

    // 거절당한 token을 버리면 적어 둔 다음 것을 준다.
    private class FakeCredentials : GitHubCredentialProvider {
        val tokens: MutableMap<RepositoryRef, MutableList<String>> = ConcurrentHashMap()

        // 이름이 바뀐 저장소.
        val names: MutableMap<RepositoryRef, String> = ConcurrentHashMap()

        override fun access(repository: RepositoryRef): GitHubAccess = GitHubAccess(names[repository] ?: repository.name, tokens.getValue(repository).first())

        override fun discard(repository: RepositoryRef, token: String): Boolean {
            val left: MutableList<String> = tokens.getValue(repository)
            if (left.size == 1) return false
            left.remove(token)
            return true
        }
    }

    companion object {
        private val FIRST = RepositoryRef("octo/first")
        private val SECOND = RepositoryRef("octo/second")
    }
}
