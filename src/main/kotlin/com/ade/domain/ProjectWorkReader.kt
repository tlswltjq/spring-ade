package com.ade.domain

import com.ade.ConditionalOnAppMode
import com.ade.storage.ProjectRepository
import com.ade.storage.ProjectWorkRepository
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
) {
    fun summarize(projects: List<Project>): List<ProjectSummary> {
        val ids: List<ProjectId> = projects.map { it.id }
        val counts: Map<ProjectId, Map<TaskStage, Int>> = projectWorkRepository.countStages(ids)
        val undecided: Map<ProjectId, Int> = projectWorkRepository.countUndecided(ids)
        return projects.map { ProjectSummary(it, counts[it.id].orEmpty(), undecided[it.id] ?: 0) }
    }

    // 여러 프로젝트의 끝나지 않은 작업과 사람이 정할 분석. 작업은 지금 도는 것부터 단계마다 모으고, 그 안에서는 마지막으로 바뀐 것부터다. 보관한 프로젝트의 것은 뺀다.
    // 한 단계에 많이 쌓여도 다른 단계가 밀려나지 않게 단계마다 조금씩 읽는다. 모두 몇 개인지는 summarize가 센다.
    fun readOngoing(projects: List<Project>): OngoingWork {
        val open: List<Project> = projects.filter { it.state != ProjectState.ARCHIVED }
        val ids: List<ProjectId> = open.map { it.id }
        val tasks: List<TaskSummary> = taskSummaryReader.readAll(OngoingStages.ORDER.flatMap { projectWorkRepository.findTasks(ids, it, OngoingStages.MAX_TASKS, offset = 0) })
        val waiting: Set<ProjectId> = projectWorkRepository.countUndecided(ids).keys
        return OngoingWork(tasks, open.filter { it.id in waiting }.flatMap { readUndecided(it) }.sortedByDescending { it.entry.analysis.createdAt }.take(OngoingStages.MAX_TASKS))
    }

    private fun readUndecided(project: Project): List<UndecidedAnalysis> {
        val entries: List<AnalysisEntry> = projectWorkRepository.findUndecided(project.id, OngoingStages.MAX_TASKS)
        val titles: Map<Int, String> = issueTitles.find(project.ref, entries.map { it.analysis.issueNumber })
        return entries.map { UndecidedAnalysis(project.id, it, titles[it.analysis.issueNumber]) }
    }

    fun readOverview(project: Project) = ProjectOverview(
        summary = summarize(listOf(project)).single(),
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
        private const val MAX_PRIORS = 100
    }
}
