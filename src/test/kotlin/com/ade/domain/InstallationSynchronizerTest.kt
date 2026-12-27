package com.ade.domain

import com.ade.AppModeTest
import com.ade.application.SynchronizeInstallations
import com.ade.storage.FakeGitHubApp
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.jdbc.core.simple.JdbcClient

class InstallationSynchronizerTest(
    @param:Autowired private val synchronizer: InstallationSynchronizer,
    @param:Autowired private val synchronizeInstallations: SynchronizeInstallations,
    @param:Autowired private val credentials: GitHubCredentialProvider,
    @param:Autowired private val projectMover: ProjectMover,
    @param:Autowired private val jdbcClient: JdbcClient,
) : AppModeTest() {
    private val viewer: Viewer by lazy { testProjects.viewer().also { install(it) } }
    private val installation: Long by lazy { viewer.gitHubUserId }

    private fun repository(name: String): FakeGitHubApp.Repository = GITHUB.addRepository(installation, "${viewer.login}/$name", hasGit = false)

    @Test
    @DisplayName("새 설치와 그 저장소를 적는다. 누가 연결하기 전에는 어느 workspace의 것도 아니다")
    fun storesNew() {
        val fresh: Long = GITHUB.install("newcomer")
        val added: FakeGitHubApp.Repository = GITHUB.addRepository(fresh, "newcomer/app", hasGit = false)

        synchronizeInstallations.execute()

        assertEquals("newcomer", installationRepository.find(fresh)?.accountLogin)
        assertNull(jdbcClient.sql("select workspace_id from github_installation where id = ?").param(fresh).query(String::class.java).optional().orElse(null))
        assertEquals("newcomer/app", installationRepository.findRepository(added.id)?.name)
        assertEquals(listOf(added.id), installationRepository.findRepositories(fresh).map { it.id })
        assertFalse(installationRepository.isAccessible(added.id, viewer.workspaceId))
    }

    @Test
    @DisplayName("저장소의 이름이 바뀌면 이름만 바꾸고, 옛 이름을 쓰는 새 저장소가 프로젝트를 이어받지 않는다")
    fun followsRename() {
        val old: FakeGitHubApp.Repository = repository("app")
        val project: Project = register(viewer, old)
        GITHUB.rename(old.id, "${viewer.login}/renamed")
        val taker: FakeGitHubApp.Repository = repository("app")

        synchronizer.synchronize(installation)

        val now: Project = get(project.id)
        assertEquals(old.id to "${viewer.login}/renamed", now.repository.id to now.repository.name)
        assertEquals(ProjectState.READY, now.state)
        assertNull(projectRepository.findByRepository(taker.id))
        assertEquals("${viewer.login}/renamed", credentials.access(project.ref).name)
    }

    @Test
    @DisplayName("저장소가 다른 계정으로 옮겨지면, 그 계정에 App이 있어도 막는다")
    fun blocksTransferred() {
        val other: Viewer = testProjects.viewer().also { install(it) }
        val moved: FakeGitHubApp.Repository = repository("app")
        val gone: FakeGitHubApp.Repository = repository("gone")
        val projects: List<Project> = listOf(register(viewer, moved), register(viewer, gone))
        GITHUB.transfer(moved.id, "${other.login}/app", other.gitHubUserId)
        GITHUB.transfer(gone.id, "stranger/gone", installationId = null)

        // 옮겨 간 쪽을 먼저 맞춰도 같다.
        listOf(other.gitHubUserId, installation, other.gitHubUserId).forEach { synchronizer.synchronize(it) }

        assertEquals(listOf(ProjectState.BLOCKED, ProjectState.BLOCKED), projects.map { get(it.id).state })
        assertEquals(other.gitHubUserId, get(projects[0].id).repository.installationId)
        assertTrue("다른 계정" in get(projects[0].id).blockedReason.orEmpty())
        // 사람이 풀어도 다른 workspace의 설치로는 쓰지 못한다.
        projectMover.unblock(projects[0].id, viewer.userId)
        assertThrows(RepositoryAccessLostException::class.java) { credentials.access(projects[0].ref) }
    }

    @Test
    @DisplayName("설치의 저장소 목록에서 빠진 것만 막고, 다시 넣어도 저절로 풀지 않는다")
    fun blocksRemovedRepository() {
        val removed: Project = register(viewer, repository("removed"))
        val kept: Project = register(viewer, repository("kept"))
        GITHUB.removeFromInstallation(removed.repository.id)

        synchronizer.synchronize(installation)
        assertEquals(listOf(ProjectState.BLOCKED, ProjectState.READY), listOf(removed, kept).map { get(it.id).state })
        assertFalse(installationRepository.isAccessible(removed.repository.id, viewer.workspaceId))

        GITHUB.addToInstallation(installation, removed.repository.id)
        synchronizer.synchronize(installation)
        assertEquals(ProjectState.BLOCKED, get(removed.id).state)
        assertTrue(installationRepository.isAccessible(removed.repository.id, viewer.workspaceId))
        projectMover.unblock(removed.id, viewer.userId)
        synchronizer.synchronize(installation)
        assertEquals(ProjectState.DRAFT, get(removed.id).state)
        assertTrue(credentials.access(removed.ref).token.isNotEmpty())
    }

    @Test
    @DisplayName("설치가 멈추거나 지워지면 그 프로젝트를 모두 막는다. 기록은 지우지 않는다")
    fun blocksLostInstallation() {
        val project: Project = register(viewer, repository("app"))
        GITHUB.suspend(installation)
        synchronizer.synchronize(installation)
        assertEquals(InstallationStatus.SUSPENDED to ProjectState.BLOCKED, installationRepository.find(installation)?.status to get(project.id).state)

        GITHUB.unsuspend(installation)
        synchronizer.synchronize(installation)
        assertEquals(InstallationStatus.ACTIVE to ProjectState.BLOCKED, installationRepository.find(installation)?.status to get(project.id).state)

        GITHUB.uninstall(installation)
        synchronizeInstallations.execute()
        assertEquals(InstallationStatus.REMOVED, installationRepository.find(installation)?.status)
        // 다시 설치하면 id가 다르다.
        val again: Long = GITHUB.install(viewer.login, viewer.gitHubUserId)
        GITHUB.addToInstallation(again, project.repository.id)
        synchronizeInstallations.execute()
        assertEquals(ProjectState.BLOCKED to again, get(project.id).let { it.state to it.repository.installationId })
    }

    @Test
    @DisplayName("GitHub에 닿지 않거나 하나만 없다고 하면 아무것도 바꾸지 않는다")
    fun keepsWhenUnreachable() {
        val project: Project = register(viewer, repository("app"))
        GITHUB.removeFromInstallation(project.repository.id)
        fun assertKept() {
            assertThrows(GitHubUnavailableException::class.java) { synchronizer.synchronize(installation) }
            assertEquals(ProjectState.READY, get(project.id).state)
            assertTrue(installationRepository.isAccessible(project.repository.id, viewer.workspaceId))
        }

        GITHUB.intercept = { exchange -> false.also { exchange.sendResponseHeaders(503, -1) } }
        assertKept()
        assertThrows(GitHubUnavailableException::class.java) { synchronizeInstallations.execute() }
        // 저장소의 목록만 읽지 못했다.
        GITHUB.intercept = { exchange -> (exchange.requestURI.path != "/installation/repositories").also { if (!it) exchange.sendResponseHeaders(502, -1) } }
        assertKept()
        // 목록에는 있는데 하나만 읽으면 없다고 한다.
        GITHUB.intercept = { exchange -> (exchange.requestURI.path != "/app/installations/$installation").also { if (!it) exchange.sendResponseHeaders(404, -1) } }
        assertKept()
    }

    @Test
    @DisplayName("설치 하나를 읽지 못해도 다른 설치는 맞춘다")
    fun isolatesFailure() {
        val broken: Project = register(viewer, repository("broken"))
        val other: Viewer = testProjects.viewer().also { install(it) }
        val working: FakeGitHubApp.Repository = GITHUB.addRepository(other.gitHubUserId, "${other.login}/app", hasGit = false)
        val project: Project = register(other, working)
        GITHUB.rename(working.id, "${other.login}/renamed")
        GITHUB.intercept = { exchange -> (exchange.requestURI.path != "/app/installations/$installation/access_tokens").also { if (!it) exchange.sendResponseHeaders(500, -1) } }

        assertEquals(1, synchronizeInstallations.execute())

        assertEquals("${other.login}/renamed", get(project.id).repository.name)
        assertTrue(credentials.access(project.ref).token.isNotEmpty())
        assertThrows(GitHubUnavailableException::class.java) { credentials.access(broken.ref) }
        assertEquals(ProjectState.READY, get(broken.id).state)
    }
}
