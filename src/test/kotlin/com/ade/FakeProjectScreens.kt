package com.ade

import com.ade.application.ActivateProject
import com.ade.application.ArchiveProject
import com.ade.application.CancelVerification
import com.ade.application.GetInstallations
import com.ade.application.GetProjectSetup
import com.ade.application.GetRepositoryCandidates
import com.ade.application.PauseProject
import com.ade.application.RecheckProject
import com.ade.application.RegisterProject
import com.ade.application.RestoreProject
import com.ade.application.ResumeProject
import com.ade.application.SaveProjectSettings
import com.ade.application.StartVerification
import com.ade.application.SuggestProjectSettings
import com.ade.domain.AgentRuntime
import com.ade.domain.Analysis
import com.ade.domain.GitHubInstallation
import com.ade.domain.IssueAuthor
import com.ade.domain.IssueList
import com.ade.domain.IssuePage
import com.ade.domain.ListedIssue
import com.ade.domain.Project
import com.ade.domain.ProjectAccess
import com.ade.domain.ProjectCatalog
import com.ade.domain.ProjectId
import com.ade.domain.ProjectRegistration
import com.ade.domain.ProjectRevision
import com.ade.domain.ProjectSettings
import com.ade.domain.ProjectSetup
import com.ade.domain.ProjectState
import com.ade.domain.ProjectVerification
import com.ade.domain.RepositoryCandidate
import com.ade.domain.RepositoryCandidates
import com.ade.domain.RepositoryNotAllowedException
import com.ade.domain.RepositoryRef
import com.ade.domain.SettingsSuggestion
import com.ade.domain.TargetRepository
import com.ade.domain.Task
import com.ade.domain.Viewer
import com.ade.storage.ProjectRepository
import java.time.Instant
import java.util.concurrent.CopyOnWriteArrayList
import org.mockito.Mockito
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Primary

// 프로젝트의 화면이 쓰는 등록과 확인의 기능과 GitHub를 대신한다. 화면이 무엇을 부르는지 적어 두고, 정해 준 것을 돌려준다. @Import로 넣는다.
// 진짜 기능처럼 보는 사람의 프로젝트인지 먼저 확인한다.
@TestConfiguration
class FakeProjectScreens(
    private val projectAccess: ProjectAccess,
    private val projectRepository: ProjectRepository,
) {
    // 부른 기능의 이름과, 보는 사람과 token을 뺀 인자.
    val calls: MutableList<String> = CopyOnWriteArrayList()

    // 다음에 부르는 기능 하나를 거절한다. 조회는 거절하지 않는다.
    @Volatile
    var rejection: RuntimeException? = null

    @Volatile
    var installations: List<GitHubInstallation> = emptyList()

    @Volatile
    var candidates: List<RepositoryCandidate> = emptyList()

    @Volatile
    var hasNextCandidates: Boolean = false

    @Volatile
    var registration: ProjectRegistration? = null

    @Volatile
    var suggestion: SettingsSuggestion? = null

    // 마지막으로 저장한 설정을 확인한 것.
    @Volatile
    var verification: ProjectVerification? = null

    @Volatile
    var profiles: Map<String, AgentRuntime> = emptyMap()

    // 마지막에 저장하려던 설정.
    @Volatile
    var saved: ProjectSettings? = null

    val issues = FakeIssueList()

    fun reset() {
        calls.clear()
        rejection = null
        installations = emptyList()
        candidates = emptyList()
        hasNextCandidates = false
        registration = null
        suggestion = null
        verification = null
        profiles = emptyMap()
        saved = null
        issues.reset()
    }

    @Bean
    @Primary
    fun fakeIssueList(): IssueList = issues

    // 설정을 DB의 프로젝트에서 읽는다. 진짜 것이 생기면 지운다.
    @Bean
    @Primary
    fun testProjectCatalog(): ProjectCatalog = object : ProjectCatalog {
        override fun findAll(): List<TargetRepository> = emptyList()

        override fun findReady(): List<TargetRepository> = emptyList()

        override fun getReady(repository: RepositoryRef): TargetRepository {
            val project: Project = repository.projectId?.let { projectRepository.find(it) }?.takeIf { it.state == ProjectState.READY } ?: throw RepositoryNotAllowedException()
            val revision: ProjectRevision = checkNotNull(projectRepository.findRevision(checkNotNull(project.activeRevisionId)))
            return with(revision) { TargetRepository(project.repository.name, settings.baseBranch, runtime, settings.checks, project.id, id, settings.agent, settings.analyst) }
        }

        override fun findFor(task: Task): TargetRepository? = null

        override fun findFor(analysis: Analysis): TargetRepository? = null

        override fun findRuntimes(): Set<AgentRuntime> = emptySet()
    }

    @Bean
    @Primary
    fun fakeGetInstallations(): GetInstallations = fake(GetInstallations::class.java) { installations }

    @Bean
    @Primary
    fun fakeGetRepositoryCandidates(): GetRepositoryCandidates = fake(GetRepositoryCandidates::class.java) { RepositoryCandidates(candidates, it.last() as Int, hasNextCandidates) }

    @Bean
    @Primary
    fun fakeRegisterProject(): RegisterProject = fake(RegisterProject::class.java) { checkNotNull(registration) }

    @Bean
    @Primary
    fun fakeGetProjectSetup(): GetProjectSetup = fake(GetProjectSetup::class.java, isRead = true) {
        val project: Project = projectOf(it)
        ProjectSetup(
            project, project.activeRevisionId?.let { id -> projectRepository.findRevision(id) }, projectRepository.findLatestRevision(project.id), verification, profiles,
            AgentRuntime("ade-agent"), taskAgents = listOf("kotlin-backend"), analysisAgents = listOf("analyst"),
        )
    }

    @Bean
    @Primary
    fun fakeSuggestProjectSettings(): SuggestProjectSettings = fake(SuggestProjectSettings::class.java) { checkNotNull(suggestion) }

    @Bean
    @Primary
    fun fakeSaveProjectSettings(): SaveProjectSettings = fake(SaveProjectSettings::class.java) {
        val project: Project = projectOf(it)
        val settings: ProjectSettings = it[2] as ProjectSettings
        saved = settings
        projectRepository.findLatestRevision(project.id)
    }

    @Bean
    @Primary
    fun fakeStartVerification(): StartVerification = fake(StartVerification::class.java) { verification }

    @Bean
    @Primary
    fun fakeCancelVerification(): CancelVerification = fake(CancelVerification::class.java) {}

    @Bean
    @Primary
    fun fakeActivateProject(): ActivateProject = fake(ActivateProject::class.java) {}

    @Bean
    @Primary
    fun fakePauseProject(): PauseProject = fake(PauseProject::class.java) {}

    @Bean
    @Primary
    fun fakeResumeProject(): ResumeProject = fake(ResumeProject::class.java) {}

    @Bean
    @Primary
    fun fakeArchiveProject(): ArchiveProject = fake(ArchiveProject::class.java) {}

    @Bean
    @Primary
    fun fakeRestoreProject(): RestoreProject = fake(RestoreProject::class.java) {}

    @Bean
    @Primary
    fun fakeRecheckProject(): RecheckProject = fake(RecheckProject::class.java) { projectOf(it) }

    // 값 하나를 감싼 class(ProjectId 등)는 그 값으로 온다.
    private fun <T : Any> fake(type: Class<T>, isRead: Boolean = false, answer: (Array<Any?>) -> Any?): T = Mockito.mock(type) { invocation ->
        if (!invocation.method.name.startsWith("execute")) return@mock null
        val arguments: Array<Any?> = invocation.arguments
        if (arguments.getOrNull(1) is String) projectOf(arguments)
        if (!isRead) {
            // 보는 사람과, token이나 프로젝트를 뺀다.
            calls += "${type.simpleName} ${arguments.drop(2).filter { it !is ProjectSettings }.joinToString(" ")}".trim()
            rejection?.let {
                rejection = null
                throw it
            }
        }
        answer(arguments).takeIf { it != Unit }
    }

    private fun projectOf(arguments: Array<Any?>): Project = projectAccess.get(arguments[0] as Viewer, ProjectId(arguments[1] as String))
}

class FakeIssueList : IssueList {
    // 저장소의 이름마다의 이슈.
    val issues: MutableMap<String, List<ListedIssue>> = mutableMapOf()

    @Volatile
    var failure: RuntimeException? = null

    fun reset() {
        issues.clear()
        failure = null
    }

    override fun findOpen(repository: RepositoryRef, page: Int): IssuePage {
        failure?.let { throw it }
        val open: List<ListedIssue> = issues[repository.name].orEmpty().filter { it.isOpen }
        return IssuePage(open.drop(page * IssuePage.SIZE).take(IssuePage.SIZE), open.size > (page + 1) * IssuePage.SIZE)
    }

    override fun find(repository: RepositoryRef, number: Int): ListedIssue? {
        failure?.let { throw it }
        return issues[repository.name].orEmpty().find { it.number == number }
    }
}

fun testIssue(number: Int, title: String = "이슈 $number", association: String = "OWNER", isOpen: Boolean = true) =
    ListedIssue(number, title, IssueAuthor("octocat", association), isOpen, Instant.now())
