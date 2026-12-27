package com.ade.domain

import com.ade.ConditionalOnAppMode
import com.ade.storage.AutoMergeRepository
import com.ade.storage.ProjectRepository
import com.ade.storage.ProjectWorkRepository
import java.time.Instant
import org.springframework.stereotype.Component

// 프로젝트에 맡긴 일을 읽는다. 볼 수 있는 프로젝트인지는 부르는 쪽이 ProjectAccess로 먼저 확인한다. 여기서는 그 프로젝트의 것만 찾는다.
@Component
@ConditionalOnAppMode
class ProjectWorkReader(
    private val projectRepository: ProjectRepository,
    private val projectWorkRepository: ProjectWorkRepository,
    private val taskSummaryReader: TaskSummaryReader,
    private val agentReader: AgentReader,
    private val agentResources: AgentResources,
    private val issueList: IssueList,
    private val issueTitles: IssueTitles,
    private val autoMergeReader: AutoMergeReader,
    private val autoMergeRepository: AutoMergeRepository,
    private val inboxReader: InboxReader,
    private val projectSetupReader: ProjectSetupReader,
) {
    fun summarize(projects: List<Project>): List<ProjectSummary> {
        val ids: List<ProjectId> = projects.map { it.id }
        val counts: Map<ProjectId, Map<TaskStage, Int>> = projectWorkRepository.countStages(ids)
        val undecided: Map<ProjectId, Int> = projectWorkRepository.countUndecided(ids)
        return projects.map { ProjectSummary(it, counts[it.id].orEmpty(), undecided[it.id] ?: 0) }
    }

    // projects는 그 작업 공간의 모든 프로젝트다.
    fun readOngoing(workspaceId: WorkspaceId, projects: List<Project>): OngoingWork {
        val ids: List<ProjectId> = projects.map { it.id }
        val counts: Map<ProjectId?, InboxCounts> = inboxReader.countByProject(workspaceId)
        val total: InboxCounts = counts.values.fold(InboxCounts.EMPTY) { all, one -> all + one }
        val changes: Map<ProjectId, Instant> = projectWorkRepository.findLastChanges(ids)
        val policies: Map<ProjectId, AutoMergePolicy> = autoMergeRepository.findPolicies(ids)
        return OngoingWork(
            inbox = inboxReader.read(workspaceId, total, OngoingWork.MAX_TODOS, OngoingWork.MAX_TASKS),
            activities = ids.associateWith { ProjectActivity(counts[it] ?: InboxCounts.EMPTY, changes[it], policies[it] ?: AutoMergePolicy.DEFAULT) },
            start = if (total.total + total.working + total.waiting > 0) null else findStart(projects),
        )
    }

    // 맡길 수 있는 프로젝트부터, 없으면 맡길 수 있게 되기까지 가까운 것부터 고른다. 접근을 잃은 것은 할 일에 이미 있다.
    private fun findStart(projects: List<Project>): StartPoint? =
        START_ORDER.firstNotNullOfOrNull { state -> projects.firstOrNull { it.state == state } }?.let { StartPoint(it, projectSetupReader.read(it), readiness(it, AgentWork.TASK)) }

    fun readOverview(project: Project) = ProjectOverview(
        summary = summarize(listOf(project)).single(),
        counts = inboxReader.countByProject(project.workspaceId)[project.id] ?: InboxCounts.EMPTY,
        tasks = readiness(project, AgentWork.TASK),
        analyses = readiness(project, AgentWork.ANALYSIS),
        recentTasks = taskSummaryReader.readAll(projectWorkRepository.findTasks(project.id, stage = null, RECENT, offset = 0)),
        undecided = projectWorkRepository.findUndecided(project.id, RECENT),
    )

    // 마지막으로 바뀐 것부터다.
    fun readTasks(project: Project, stage: TaskStage?, page: Int): ProjectTasks =
        readPage(project, stage, page) { size, offset -> projectWorkRepository.findTasks(project.id, stage, size, offset) }

    // PR을 연 작업. 열린 PR부터, 그 안에서는 새로 연 것부터다.
    fun readPullRequests(project: Project, page: Int): ProjectTasks =
        readPage(project, stage = null, page) { size, offset -> projectWorkRepository.findTasksWithPullRequest(project.id, size, offset) }

    // GitHub를 부른다. 트랜잭션 안에서 부르지 않는다.
    fun readIssues(project: Project, page: Int): ProjectIssues {
        val (found: IssuePage?, failure: IssuesUnreadableException?) = readGitHub { issueList.findOpen(project.ref, page) }
        val issues: List<ListedIssue> = found?.issues.orEmpty()
        issueTitles.remember(project.ref, issues)
        val numbers: List<Int> = issues.map { it.number }
        val tasks: Map<Int, List<TaskSummary>> = tasksOf(project, numbers).groupBy { it.task.issueNumber }
        val analyses: Map<Int, List<AnalysisEntry>> = projectWorkRepository.findAnalyses(project.id, numbers).groupBy { it.analysis.issueNumber }
        return ProjectIssues(project, issues.map { IssueWork(it, tasks[it.number].orEmpty(), analyses[it.number].orEmpty()) }, readiness(project, AgentWork.TASK), page, found?.hasNext ?: false, failure)
    }

    // GitHub를 부른다. 트랜잭션 안에서 부르지 않는다.
    fun readIssue(project: Project, number: Int): ProjectIssue {
        val (issue: ListedIssue?, failure: IssuesUnreadableException?) = readGitHub { issueList.find(project.ref, number) }
        issue?.let { issueTitles.remember(project.ref, listOf(it)) }
        return ProjectIssue(
            project, number, issue, failure,
            tasks = tasksOf(project, listOf(number)),
            analyses = projectWorkRepository.findAnalyses(project.id, listOf(number)),
            taskReadiness = readiness(project, AgentWork.TASK),
            analysisReadiness = readiness(project, AgentWork.ANALYSIS),
            priors = taskSummaryReader.readAll(projectWorkRepository.findUnfinishedTasks(project.id, MAX_PRIORS)),
        )
    }

    private fun readPage(project: Project, stage: TaskStage?, page: Int, find: (Int, Long) -> List<TaskId>): ProjectTasks {
        // 다음 쪽이 있는지 알려고 하나 더 읽는다.
        val ids: List<TaskId> = find(ProjectTasks.PAGE_SIZE + 1, page.toLong() * ProjectTasks.PAGE_SIZE)
        return ProjectTasks(summarize(listOf(project)).single(), stage, taskSummaryReader.readAll(ids.take(ProjectTasks.PAGE_SIZE), autoMergeReader.findAll(project, ids)), page, hasNext = ids.size > ProjectTasks.PAGE_SIZE)
    }

    private fun tasksOf(project: Project, numbers: List<Int>): List<TaskSummary> = taskSummaryReader.readAll(projectWorkRepository.findTasksOf(project.id, numbers))

    private fun readiness(project: Project, work: AgentWork): WorkReadiness {
        val agents: List<RegisteredAgent> = agentReader.readAll().filter { it.profile.executor.work == work }
        val settings: ProjectSettings? = project.activeRevisionId?.let { projectRepository.findRevision(it) }?.settings
        val default: String? = when (work) {
            AgentWork.TASK -> settings?.agent ?: agentReader.defaults.taskFor(project.repository.name)
            AgentWork.ANALYSIS -> settings?.analyst ?: agentReader.defaults.analysis
        }
        val obstacle: WorkObstacle? = when {
            project.state != ProjectState.READY -> WorkObstacle.PROJECT_NOT_READY
            agents.isEmpty() -> WorkObstacle.NO_AGENT
            !hasResource(agents) -> WorkObstacle.NO_RESOURCE
            else -> null
        }
        return WorkReadiness(obstacle, agents.map { it.profile.name }, default?.takeIf { name -> agents.any { it.profile.name == name } })
    }

    // 지금 비어 있는지는 보지 않는다. 비어 있지 않으면 기다렸다가 실행한다.
    private fun hasResource(agents: List<RegisteredAgent>): Boolean = try {
        agentResources.candidatesOfEach(agents)
        true
    } catch (_: AgentRejectedException) {
        false
    }

    // GitHub에 닿지 않아도 서버에 있는 것은 보여 줄 수 있게, 읽지 못한 이유를 돌려준다.
    private fun <T> readGitHub(read: () -> T): Pair<T?, IssuesUnreadableException?> = try {
        read() to null
    } catch (e: GitHubUnavailableException) {
        rethrowIfInterrupted(e)
        null to IssuesUnreadableException(isTemporary = true, e.retryAfter)
    } catch (e: IllegalStateException) {
        rethrowIfInterrupted(e)
        null to IssuesUnreadableException(isTemporary = false)
    }

    companion object {
        private const val RECENT = 5
        private val START_ORDER: List<ProjectState> = listOf(ProjectState.READY, ProjectState.DRAFT, ProjectState.VERIFYING, ProjectState.PAUSED)
        private const val MAX_PRIORS = 100
    }
}
