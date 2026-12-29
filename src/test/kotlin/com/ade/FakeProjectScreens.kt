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
import com.ade.domain.Check
import com.ade.domain.GitHubInstallation
import com.ade.domain.GoalIssues
import com.ade.domain.IssueAuthor
import com.ade.domain.IssueList
import com.ade.domain.IssuePage
import com.ade.domain.ListedIssue
import com.ade.domain.Project
import com.ade.domain.ProjectAccess
import com.ade.domain.ProjectId
import com.ade.domain.ProjectRegistration
import com.ade.domain.ProjectRevision
import com.ade.domain.ProjectSettings
import com.ade.domain.ProjectSetup
import com.ade.domain.ProjectVerification
import com.ade.domain.RecheckId
import com.ade.domain.RepositoryCandidate
import com.ade.domain.RepositoryCandidates
import com.ade.domain.RepositoryRef
import com.ade.domain.RevisionId
import com.ade.domain.SettingsSuggestion
import com.ade.domain.Viewer
import com.ade.storage.ProjectRepository
import java.time.Duration
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap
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
    var suggestion: SettingsSuggestion = SUGGESTION

    // 작업을 맡는 에이전트로 등록된 것.
    @Volatile
    var taskAgents: List<String> = listOf("kotlin-backend")

    // 마지막으로 저장한 설정을 확인한 것.
    @Volatile
    var verification: ProjectVerification? = null

    @Volatile
    var profiles: Map<String, AgentRuntime> = emptyMap()

    // 마지막에 저장하려던 설정.
    @Volatile
    var saved: ProjectSettings? = null

    // 권한을 다시 확인할 때 함께 할 일.
    @Volatile
    var onRecheck: () -> RecheckId = { RecheckId(0, 0, 0) }

    val issues = FakeIssueList()
    val createdIssues = FakeGoalIssues(issues)

    fun reset() {
        calls.clear()
        rejection = null
        installations = emptyList()
        candidates = emptyList()
        hasNextCandidates = false
        registration = null
        suggestion = SUGGESTION
        taskAgents = listOf("kotlin-backend")
        verification = null
        profiles = emptyMap()
        saved = null
        onRecheck = { RecheckId(0, 0, 0) }
        issues.reset()
        createdIssues.reset()
    }

    @Bean
    @Primary
    fun fakeIssueList(): IssueList = issues

    @Bean
    @Primary
    fun fakeGoalIssues(): GoalIssues = createdIssues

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
            AgentRuntime("ade-agent"), taskAgents, analysisAgents = listOf("analyst"), reviewAgents = taskAgents + "reader",
        )
    }

    @Bean
    @Primary
    fun fakeSuggestProjectSettings(): SuggestProjectSettings = fake(SuggestProjectSettings::class.java) { suggestion }

    @Bean
    @Primary
    fun fakeSaveProjectSettings(): SaveProjectSettings = fake(SaveProjectSettings::class.java) {
        val project: Project = projectOf(it)
        val settings: ProjectSettings = it[2] as ProjectSettings
        saved = settings
        projectRepository.findLatestRevision(project.id) ?: ProjectRevision(RevisionId("rev_first"), project.id, 1, settings, AgentRuntime("ade-agent"), createdBy = null, Instant.now())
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
    fun fakeRecheckProject(): RecheckProject = fake(RecheckProject::class.java) { onRecheck() }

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

    companion object {
        // 저장소의 맨 위에서 make test를 실행하는 제안.
        private val SUGGESTION = SettingsSuggestion(ProjectSettings("main", null, null, null, listOf(Check(listOf("."), "make test", Duration.ofMinutes(15)))), emptyList(), AgentRuntime("ade-agent"))
    }
}

class FakeIssueList : IssueList {
    // 저장소의 이름마다의 이슈.
    val issues: MutableMap<String, List<ListedIssue>> = mutableMapOf()

    // 하나씩 찾은 이슈의 번호.
    val asked: MutableList<Int> = CopyOnWriteArrayList()

    @Volatile
    var failure: RuntimeException? = null

    fun reset() {
        issues.clear()
        asked.clear()
        failure = null
    }

    override fun findOpen(repository: RepositoryRef, page: Int): IssuePage {
        failure?.let { throw it }
        val open: List<ListedIssue> = issues[repository.name].orEmpty().filter { it.isOpen }
        return IssuePage(open.drop(page * IssuePage.SIZE).take(IssuePage.SIZE), open.size > (page + 1) * IssuePage.SIZE)
    }

    override fun findAllOpen(repository: RepositoryRef): List<ListedIssue> {
        failure?.let { throw it }
        return issues[repository.name].orEmpty().filter { it.isOpen }
    }

    override fun find(repository: RepositoryRef, number: Int): ListedIssue? {
        asked += number
        failure?.let { throw it }
        return issues[repository.name].orEmpty().find { it.number == number }
    }
}

// 만든 이슈는 이슈의 목록에 더한다.
class FakeGoalIssues(
    private val list: FakeIssueList,
) : GoalIssues {
    // 만든 이슈의 번호와 본문.
    val created: MutableMap<Int, String> = ConcurrentHashMap()

    // 있으면 만들지 않고 던진다.
    @Volatile
    var failure: RuntimeException? = null

    fun reset() {
        created.clear()
        failure = null
    }

    override fun create(repository: RepositoryRef, title: String, body: String): Int {
        failure?.let { throw it }
        val number: Int = FIRST + created.size
        created[number] = body
        list.issues[repository.name] = list.issues[repository.name].orEmpty() + testIssue(number, title)
        return number
    }

    override fun findByMark(repository: RepositoryRef, mark: String, since: Instant): Int? = created.entries.find { it.value.startsWith(mark) }?.key

    override fun close(repository: RepositoryRef, number: Int, done: Boolean) = error("화면은 이슈를 닫지 않는다")

    companion object {
        private const val FIRST = 501
    }
}

fun testIssue(number: Int, title: String = "이슈 $number", association: String = "OWNER", isOpen: Boolean = true, isGoal: Boolean = false) =
    ListedIssue(number, title, IssueAuthor("octocat", association), isOpen, Instant.now(), isGoal)
