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
    private val workReadinessReader: WorkReadinessReader,
    private val issueList: IssueList,
    private val issueTitles: IssueTitles,
    private val autoMergeReader: AutoMergeReader,
    private val workOverlaps: WorkOverlaps,
    private val recheckReader: RecheckReader,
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
        val ids: List<ProjectId> = projects.filter { it.state != ProjectState.ARCHIVED }.map { it.id }
        return OngoingWork(
            tasks = taskSummaryReader.readAll(OngoingStages.ORDER.flatMap { projectWorkRepository.findTasks(ids, it, OngoingStages.MAX_TASKS, offset = 0) }),
            undecided = projectWorkRepository.findUndecided(ids, OngoingStages.MAX_TASKS),
        )
    }

    fun readOverview(project: Project) = ProjectOverview(
        summary = summarize(listOf(project)).single(),
        tasks = workReadinessReader.read(project, AgentWork.TASK),
        analyses = workReadinessReader.read(project, AgentWork.ANALYSIS),
        recentTasks = taskSummaryReader.readAll(projectWorkRepository.findTasks(project.id, stage = null, RECENT, offset = 0)),
        undecided = projectWorkRepository.findUndecided(project.id, RECENT),
        recheckScope = if (project.state == ProjectState.BLOCKED) recheckReader.readScope(project) else null,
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
        val overlaps: Map<Int, List<WorkOverlap>> = workOverlaps.findAll(project.ref, numbers)
        return ProjectIssues(project, issues.map { IssueWork(it, tasks[it.number].orEmpty(), analyses[it.number].orEmpty(), overlaps[it.number].orEmpty()) }, workReadinessReader.read(project, AgentWork.TASK), page, found?.hasNext ?: false, failure)
    }

    // GitHub를 부른다. 트랜잭션 안에서 부르지 않는다.
    fun readIssue(project: Project, number: Int): ProjectIssue {
        val (issue: ListedIssue?, failure: IssuesUnreadableException?) = readGitHub { issueList.find(project.ref, number) }
        issue?.let { issueTitles.remember(project.ref, listOf(it)) }
        return ProjectIssue(
            project, number, issue, failure,
            tasks = tasksOf(project, listOf(number)),
            analyses = projectWorkRepository.findAnalyses(project.id, listOf(number)),
            taskReadiness = workReadinessReader.read(project, AgentWork.TASK),
            analysisReadiness = workReadinessReader.read(project, AgentWork.ANALYSIS),
            overlaps = workOverlaps.findAll(project.ref, listOf(number))[number].orEmpty(),
            priors = findPriors(project, number),
            checks = settingsOf(project)?.checks,
        )
    }

    // 기준 branch가 다르면 병합돼도 새 작업에 들어오지 않아 고를 수 없다(TaskSubmitter).
    // 이 이슈의 멈춘 작업을 기다리는 것도 뺀다. 새 작업이 그 멈춘 작업을 대신하면 서로를 기다리게 되고(TaskSequencer), 아니면 언제까지나 시작하지 않는다.
    private fun findPriors(project: Project, issueNumber: Int): List<TaskSummary> {
        val baseBranch: String = settingsOf(project)?.baseBranch ?: return emptyList()
        return taskSummaryReader.readAll(projectWorkRepository.findUnfinishedTasks(project.id, baseBranch, MAX_PRIORS))
            .filterNot { it.blocker?.isStopped == true && it.blocker.task.issueNumber == issueNumber }
    }

    private fun readPage(project: Project, stage: TaskStage?, page: Int, find: (Int, Long) -> List<TaskId>): ProjectTasks {
        // 다음 쪽이 있는지 알려고 하나 더 읽는다.
        val ids: List<TaskId> = find(ProjectTasks.PAGE_SIZE + 1, page.toLong() * ProjectTasks.PAGE_SIZE)
        return ProjectTasks(summarize(listOf(project)).single(), stage, taskSummaryReader.readAll(ids.take(ProjectTasks.PAGE_SIZE), autoMergeReader.findAll(project, ids)), page, hasNext = ids.size > ProjectTasks.PAGE_SIZE)
    }

    private fun tasksOf(project: Project, numbers: List<Int>): List<TaskSummary> = taskSummaryReader.readAll(projectWorkRepository.findTasksOf(project.id, numbers))

    private fun settingsOf(project: Project): ProjectSettings? = project.activeRevisionId?.let { projectRepository.findRevision(it) }?.settings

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
