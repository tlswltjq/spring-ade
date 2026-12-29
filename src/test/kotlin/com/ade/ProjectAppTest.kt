package com.ade

import com.ade.domain.Check
import com.ade.domain.GitHubRepository
import com.ade.domain.Project
import com.ade.domain.ProjectRevision
import com.ade.domain.ProjectSettings
import com.ade.domain.ProjectState
import com.ade.domain.ProjectVerification
import com.ade.domain.UserToken
import com.ade.domain.VerificationQueue
import com.ade.domain.Viewer
import com.ade.storage.ProjectRepository
import com.ade.storage.VerificationRepository
import java.time.Duration
import java.util.concurrent.atomic.AtomicLong
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Tag
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.jdbc.core.simple.JdbcClient

// 프로젝트를 등록하고 확인하는 서버(ade.mode=app). 이것을 상속한 테스트는 서버와 DB, 가짜 GitHub 하나를 함께 쓴다. 확인은 테스트가 직접 실행한다.
@Tag("db")
@Import(MySqlTestConfiguration::class, TestProjects::class, TestLogin::class, FakeWorkerConfiguration::class, FakeProjectConfiguration::class)
@SpringBootTest(
    properties = [
        "ade.mode=app", "ade.worker.enabled=true", "ade.worker.initial-delay=1h",
        "ade.setup-profiles.node-24.setup=mise use --global node@24", "ade.setup-profiles.node-24.allowed-hosts=registry.npmjs.org",
        "ade.setup-profiles.other-image.image=other-image",
    ],
)
abstract class ProjectAppTest {
    @Autowired
    protected lateinit var testProjects: TestProjects

    @Autowired
    protected lateinit var gitHub: FakeInstalledGitHub

    @Autowired
    protected lateinit var workspaces: FakeVerificationWorkspaces

    @Autowired
    protected lateinit var checkRunner: FakeCheckRunner

    @Autowired
    protected lateinit var comments: FakePullRequestComments

    @Autowired
    protected lateinit var issueTracker: FakeIssueTracker

    @Autowired
    protected lateinit var snapshots: FakeRepositorySnapshots

    @Autowired
    protected lateinit var agentContainers: FakeAgentContainers

    @Autowired
    protected lateinit var projectRepository: ProjectRepository

    @Autowired
    protected lateinit var verificationRepository: VerificationRepository

    @Autowired
    protected lateinit var verificationQueue: VerificationQueue

    @Autowired
    protected lateinit var jdbcClient: JdbcClient

    protected val token = UserToken("user-token")

    protected val viewer: Viewer by lazy { testProjects.viewer().also { gitHub.install(it) } }

    @BeforeEach
    fun resetFakes() {
        gitHub.reset()
        workspaces.reset()
        checkRunner.reset()
        comments.reset()
        issueTracker.clear()
        snapshots.reset()
        agentContainers.onPrepare = {}
        // 앞의 테스트가 남긴 확인이 먼저 돌지 않게 한다.
        jdbcClient.sql("update project_verification set status = 'CANCELED' where active = 1").update()
    }

    // viewer의 설치에 저장소를 더한다. 등록하지는 않는다.
    protected fun addRepository(owner: Viewer = viewer, name: String = "octo/new-${NEXT.incrementAndGet()}", isAdmin: Boolean = true): GitHubRepository =
        GitHubRepository(NEXT.incrementAndGet(), owner.gitHubUserId, name, "main", isPrivate = true).also { gitHub.add(it, isAdmin) }

    // 등록한 프로젝트. GitHub에도 있다.
    protected fun createProject(state: ProjectState = ProjectState.DRAFT, owner: Viewer = viewer): Project = testProjects.create(owner, state).also { gitHub.add(it.repository) }

    protected fun get(project: Project): Project = checkNotNull(projectRepository.find(project.id))

    protected fun latestVerification(revision: ProjectRevision): ProjectVerification? = verificationRepository.findLatest(revision.id)

    protected fun submit(project: Project, revision: ProjectRevision): ProjectVerification = verificationQueue.submit(project.id, revision.id, viewer.userId)

    protected fun settings(
        baseBranch: String = "main",
        agent: String? = null,
        analyst: String? = null,
        setupProfile: String? = null,
        checks: List<Check> = listOf(Check(listOf("."), "./gradlew test", Duration.ofMinutes(5))),
    ) = ProjectSettings(baseBranch, agent, analyst, setupProfile, checks)

    protected fun audits(project: Project): List<String> =
        jdbcClient.sql("select action from project_audit where project_id = ? order by id").param(project.id.value).query { row, _ -> row.getString("action") }.list()

    companion object {
        private val NEXT = AtomicLong(5_000_000)
    }
}
