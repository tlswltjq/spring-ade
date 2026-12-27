package com.ade

import com.ade.domain.GitHubRepository
import com.ade.domain.Project
import com.ade.domain.ProjectId
import com.ade.domain.ProjectState
import com.ade.domain.Viewer
import com.ade.storage.FakeGitHubApp
import com.ade.storage.InstallationRepository
import com.ade.storage.ProjectRepository
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant
import java.util.UUID
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Tag
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.context.annotation.Import
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource

// 가짜 GitHub App에 연결한 서버(ade.mode=app). 이것을 상속한 테스트는 서버와 DB, 가짜 GitHub 하나를 함께 쓴다.
@Tag("db")
@AutoConfigureMockMvc
@Import(MySqlTestConfiguration::class, TestProjects::class)
@SpringBootTest(properties = ["ade.mode=app", "ade.app.id=4242", "ade.app.webhook-secret=${AppModeTest.SECRET}"])
abstract class AppModeTest {
    @Autowired
    protected lateinit var projectRepository: ProjectRepository

    @Autowired
    protected lateinit var installationRepository: InstallationRepository

    @Autowired
    protected lateinit var testProjects: TestProjects

    @AfterEach
    fun restore() {
        GITHUB.intercept = { true }
    }

    // 로그인한 사람이 연결한 설치. 설치의 id는 그 사람의 GitHub id와 같다(TestProjects).
    protected fun install(viewer: Viewer): Long = GITHUB.install(viewer.login, viewer.gitHubUserId, id = viewer.gitHubUserId)

    // GitHub에 있는 저장소를 프로젝트로 등록한다.
    protected fun register(viewer: Viewer, repository: FakeGitHubApp.Repository, state: ProjectState = ProjectState.READY): Project {
        val known = GitHubRepository(repository.id, checkNotNull(repository.installationId), repository.name, "main", isPrivate = true)
        installationRepository.save(known, Instant.EPOCH)
        val id = ProjectId("prj_" + UUID.randomUUID().toString().replace("-", ""))
        check(projectRepository.append(Project(id, viewer.workspaceId, known, state, null, null, version = 0, blockedReason = null, createdAt = Instant.EPOCH)))
        return get(id)
    }

    protected fun get(id: ProjectId): Project = checkNotNull(projectRepository.find(id))

    companion object {
        const val SECRET = "webhook-secret"

        @JvmStatic
        protected val FOLDER: Path = Files.createTempDirectory("fake-github-app").apply { toFile().deleteOnExit() }

        // 테스트가 끝나면 process와 함께 없어진다.
        @JvmStatic
        protected val GITHUB = FakeGitHubApp(Files.createDirectories(FOLDER.resolve("repositories")))

        @JvmStatic
        @DynamicPropertySource
        fun connect(registry: DynamicPropertyRegistry) {
            val key: Path = GITHUB.writePrivateKey(FOLDER.resolve("key.pem"))
            registry.add("ade.github.api-url") { GITHUB.url }
            registry.add("ade.github.git-url") { GITHUB.url }
            registry.add("ade.app.private-key-path") { "$key" }
        }
    }
}
