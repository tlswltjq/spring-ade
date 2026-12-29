package com.ade

import com.ade.domain.GitHubApp
import com.ade.domain.GitHubInstallation
import com.ade.domain.GitHubRepository
import com.ade.domain.InstallationStatus
import com.ade.domain.RepositoryRef
import com.ade.domain.UserGitHub
import com.ade.domain.UserRepository
import com.ade.domain.UserToken
import com.ade.domain.VerificationId
import com.ade.domain.VerificationWorkspace
import com.ade.domain.VerificationWorkspaces
import com.ade.domain.Viewer
import com.ade.domain.Workspace
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Primary

// 프로젝트를 등록하고 확인하는 서버를 GitHub와 git 없이 띄운다.
@TestConfiguration(proxyBeanMethods = false)
class FakeProjectConfiguration {
    @Bean
    @Primary
    fun fakeInstalledGitHub(): FakeInstalledGitHub = FakeInstalledGitHub()

    @Bean
    @Primary
    fun fakeVerificationWorkspaces(): FakeVerificationWorkspaces = FakeVerificationWorkspaces()
}

// App과 사람이 보는 GitHub. 둘이 보는 것은 같고, 사람은 저장소마다 관리자인지가 더 있다.
class FakeInstalledGitHub : GitHubApp, UserGitHub {
    private val installations: MutableList<GitHubInstallation> = CopyOnWriteArrayList()
    private val repositories: MutableList<UserRepository> = CopyOnWriteArrayList()

    // 물어볼 때마다 먼저 할 일.
    @Volatile
    lateinit var onAsk: () -> Unit

    init {
        reset()
    }

    fun reset() {
        installations.clear()
        repositories.clear()
        onAsk = {}
    }

    // 설치의 id는 TestProjects처럼 GitHub 사용자의 id와 같다.
    fun install(viewer: Viewer, status: InstallationStatus = InstallationStatus.ACTIVE) = install(viewer.gitHubUserId, viewer.login, status)

    fun install(id: Long, login: String, status: InstallationStatus = InstallationStatus.ACTIVE) {
        uninstall(id)
        installations += GitHubInstallation(id, id, login, status, mapOf("contents" to "write"))
    }

    fun uninstall(id: Long) {
        installations.removeIf { it.id == id }
    }

    fun add(repository: GitHubRepository, isAdmin: Boolean = true) {
        remove(repository.id)
        repositories += UserRepository(repository, isAdmin)
    }

    fun remove(repositoryId: Long) {
        repositories.removeIf { it.repository.id == repositoryId }
    }

    override fun readSlug(): String = "ade"

    override fun findInstallations(): List<GitHubInstallation> = installations.toList().also { onAsk() }

    override fun findInstallation(id: Long): GitHubInstallation? = findInstallations().find { it.id == id }

    override fun findRepositories(installationId: Long): List<GitHubRepository> {
        check(findInstallation(installationId)?.status == InstallationStatus.ACTIVE) { "멈춘 설치다" }
        return repositories.map { it.repository }.filter { it.installationId == installationId }
    }

    override fun findInstallations(token: UserToken): List<GitHubInstallation> = findInstallations()

    override fun findRepositories(token: UserToken, installationId: Long): List<UserRepository>? {
        findInstallation(installationId) ?: return null
        return repositories.filter { it.repository.installationId == installationId }
    }
}

class FakeVerificationWorkspaces : VerificationWorkspaces {
    // 만든 차례대로 "저장소 branch"다.
    val prepared: MutableList<String> = CopyOnWriteArrayList()

    val removed: MutableList<VerificationId> = CopyOnWriteArrayList()

    // 만들 때 함께 할 일.
    @Volatile
    lateinit var onPrepare: () -> Unit

    init {
        reset()
    }

    fun reset() {
        prepared.clear()
        removed.clear()
        onPrepare = {}
    }

    override fun prepare(id: VerificationId, repository: RepositoryRef, baseBranch: String): VerificationWorkspace {
        prepared += "${repository.name} $baseBranch"
        onPrepare()
        return VerificationWorkspace(Workspace(Path.of("/verifications", id.value), baseBranch, Path.of("/git", id.value)), COMMIT)
    }

    override fun remove(id: VerificationId, repository: RepositoryRef) {
        removed += id
    }

    companion object {
        val COMMIT: String = "b".repeat(40)
    }
}
