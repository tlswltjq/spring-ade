package com.ade.storage

import com.ade.AppModeTest
import com.ade.domain.FixedCredentialProvider
import com.ade.domain.GitHubAccess
import com.ade.domain.GitHubCredentialProvider
import com.ade.domain.GitHubEndpoint
import com.ade.domain.GitHubRepository
import com.ade.domain.InstallationStatus
import com.ade.domain.Project
import com.ade.domain.ProjectMover
import com.ade.domain.ProjectState
import com.ade.domain.PullRequestState
import com.ade.domain.RepositoryAccessLostException
import com.ade.domain.RepositoryRef
import com.ade.domain.ResourceCredentials
import com.ade.domain.Task
import com.ade.domain.TaskId
import com.ade.domain.TaskStatus
import com.ade.domain.Viewer
import com.ade.domain.Workspace
import com.ade.domain.WorkspaceRoot
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.time.Instant
import java.util.Base64
import kotlin.io.path.readText
import kotlin.io.path.writeText
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.web.client.RestClient

// GitHub App으로 등록한 저장소를 진짜 HTTP와 git으로 쓴다.
class AppCredentialsTest(
    @param:Autowired private val credentials: GitHubCredentialProvider,
    @param:Autowired private val projectMover: ProjectMover,
    @param:Autowired private val endpoint: GitHubEndpoint,
    @param:TempDir private val temp: Path,
) : AppModeTest() {
    private val git = CommandLine("git", Duration.ofMinutes(1))

    // 등록한 저장소. 작업(Task)은 프로젝트의 id를 들고 있지 않아 이름으로 찾아 넣는다.
    private val registered: MutableMap<String, RepositoryRef> = mutableMapOf()
    private val byTask: GitHubCredentialProvider = object : GitHubCredentialProvider {
        override fun access(repository: RepositoryRef): GitHubAccess = credentials.access(registered.getValue(repository.name))
        override fun discard(repository: RepositoryRef, token: String): Boolean = credentials.discard(registered.getValue(repository.name), token)
    }
    private val root = WorkspaceRoot(temp.resolve("ade"))
    private val pullRequests = HttpPullRequests(GitHubApi(endpoint, byTask))
    private val workspaces = GitWorkspaceManager(GitClones(endpoint, byTask, root), ResourceCredentials(emptyMap()), root)

    private val viewer: Viewer by lazy { testProjects.viewer().also { install(it) } }

    private fun create(name: String, isPrivate: Boolean = true): Pair<FakeGitHubApp.Repository, Project> {
        val repository: FakeGitHubApp.Repository = GITHUB.addRepository(viewer.gitHubUserId, "${viewer.login}/$name", isPrivate = isPrivate)
        return repository to register(viewer, repository).also { registered[repository.name] = it.ref }
    }

    @Test
    @DisplayName("비공개 저장소 둘이 REST, clone, fetch, push에서 서로의 token을 쓰지 않고, token은 파일에 남지 않는다")
    fun usesOwnToken() {
        val both: List<Pair<FakeGitHubApp.Repository, Project>> = listOf(create("first"), create("second"))
        GITHUB.requests.clear()

        both.forEach { (repository, project) ->
            val task: Task = task(project)
            val workspace: Workspace = workspaces.prepare(task)
            workspace.directory.resolve("file.txt").writeText("${repository.name}을 고친다")
            workspaces.push(task, "고친다")
            assertEquals("${repository.name}을 고친다", git.run(GITHUB.folderOf(repository.name), "show", "${task.branchName}:file.txt"))
            pullRequests.open(task, "제목", "본문")
            assertEquals(PullRequestState.OPEN, pullRequests.read(project.ref, 1).state)
        }

        assertEquals(emptyList<String>(), GITHUB.requests.filter { !it.endsWith(" 200") && !it.endsWith(" 201") })
        val tokens: List<String> = both.map { credentials.access(it.second.ref).token }
        assertEquals(2, tokens.toSet().size)
        // 하나의 token으로는 다른 저장소를 볼 수도 없다.
        assertEquals(404, status(both[1].first, tokens[0]))
        assertEquals(404, status(both[0].first, tokens[1]))
        assertThrows(IllegalStateException::class.java) { clone(both[1].first, tokens[0]) }
        clone(both[1].first, tokens[1])

        val secrets: List<String> = GITHUB.issuedTokens.flatMap { listOf(it, Base64.getEncoder().encodeToString("x-access-token:$it".toByteArray())) }
        val leaked: List<Path> = Files.walk(temp.resolve("ade")).use { files ->
            files.filter { Files.isRegularFile(it) && it.readText(Charsets.ISO_8859_1).let { content -> secrets.any { secret -> secret in content } } }.toList()
        }
        assertEquals(emptyList<Path>(), leaked)
    }

    @Test
    @DisplayName("fetch와 push 사이에 token이 끝나면 같은 저장소의 새 token으로 push한다")
    fun renewsBetweenFetchAndPush() {
        val (repository: FakeGitHubApp.Repository, project: Project) = create("first")
        val task: Task = task(project)
        workspaces.prepare(task).directory.resolve("file.txt").writeText("고쳤다")
        val before: String = credentials.access(project.ref).token

        GITHUB.expireInstallationTokens()
        workspaces.push(task, "고친다")

        assertEquals("고쳤다", git.run(GITHUB.folderOf(repository.name), "show", "${task.branchName}:file.txt"))
        assertFalse(credentials.access(project.ref).token == before)
        // REST도 읽는 요청은 새 token으로 한 번 더 한다.
        pullRequests.open(task, "제목", "본문")
        GITHUB.expireInstallationTokens()
        assertEquals(PullRequestState.OPEN, pullRequests.read(project.ref, 1).state)
    }

    @Test
    @DisplayName("이름을 다른 저장소가 이어받아도, 등록한 저장소의 token으로는 그 저장소를 읽거나 고치지 못한다")
    fun neverReachesNameTaker() {
        val (repository: FakeGitHubApp.Repository, project: Project) = create("first")
        val name: String = repository.name
        val task: Task = task(project)
        workspaces.prepare(task).directory.resolve("file.txt").writeText("고쳤다")
        // 아직 맞추지 않아 서버는 옛 이름을 안다.
        GITHUB.rename(repository.id, "${viewer.login}/renamed")
        val taker: FakeGitHubApp.Repository = GITHUB.addRepository(viewer.gitHubUserId, name)

        assertThrows(RuntimeException::class.java) { workspaces.push(task, "고친다") }
        assertThrows(IllegalStateException::class.java) { pullRequests.open(task, "제목", "본문") }
        assertEquals("", git.run(GITHUB.folderOf(name), "branch", "--list", task.branchName))
        assertEquals(0, taker.pullRequests.size)

        installationRepository.save(GitHubRepository(repository.id, viewer.gitHubUserId, "${viewer.login}/renamed", "main", isPrivate = true), Instant.EPOCH)
        assertEquals("${viewer.login}/renamed", credentials.access(project.ref).name)
        workspaces.push(task, "고친다")
        assertEquals("고쳤다", git.run(GITHUB.folderOf("${viewer.login}/renamed"), "show", "${task.branchName}:file.txt"))
    }

    @Test
    @DisplayName("프로젝트로 등록하지 않았거나, 막혔거나, 설치가 멈췄거나, 설치가 다른 workspace의 것이면 token을 주지 않는다")
    fun refuses() {
        fun assertRefused(repository: RepositoryRef) = assertThrows(RepositoryAccessLostException::class.java) { credentials.access(repository) }
        val (repository: FakeGitHubApp.Repository, project: Project) = create("first")
        assertTrue(credentials.access(project.ref).token.isNotEmpty())

        assertRefused(RepositoryRef(repository.name))
        installationRepository.markStatus(viewer.gitHubUserId, InstallationStatus.SUSPENDED, Instant.EPOCH)
        assertRefused(project.ref)
        installationRepository.markStatus(viewer.gitHubUserId, InstallationStatus.ACTIVE, Instant.EPOCH)
        credentials.access(project.ref)

        val blocked: Project = create("blocked").second
        projectMover.block(blocked.id, "막혔다")
        assertEquals("막혔다", assertRefused(blocked.ref).reason)

        // 등록한 사람과 다른 사람이 연결한 설치다.
        val other: Viewer = testProjects.viewer().also { install(it) }
        val foreign: FakeGitHubApp.Repository = GITHUB.addRepository(other.gitHubUserId, "${other.login}/theirs", hasGit = false)
        assertRefused(register(viewer, foreign, ProjectState.DRAFT).ref)
        assertEquals(false, credentials is FixedCredentialProvider)
    }

    private fun status(repository: FakeGitHubApp.Repository, token: String): Int = RestClient.create().get().uri("${GITHUB.url}/repos/${repository.name}/issues").headers { it.setBearerAuth(token) }
        .exchange { _, response -> response.statusCode.value() }

    private fun clone(repository: FakeGitHubApp.Repository, token: String) {
        val login: String = Base64.getEncoder().encodeToString("x-access-token:$token".toByteArray())
        git.run(temp, "-c", "http.extraHeader=Authorization: Basic $login", "clone", "--quiet", "${GITHUB.url}/${repository.name}.git", "${Files.createTempDirectory(temp, "clone")}")
    }

    private fun task(project: Project): Task =
        Task(TaskId("tsk_${project.id.value}"), project.repository.name, 1, null, null, "agent", "main", TaskStatus.RUNNING, false, null, null, Instant.EPOCH, Instant.EPOCH)
}
