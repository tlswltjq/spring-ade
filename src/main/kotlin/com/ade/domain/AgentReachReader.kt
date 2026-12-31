package com.ade.domain

import com.ade.storage.AnalysisRepository
import com.ade.storage.AutoMergeRepository
import com.ade.storage.ProjectRepository
import com.ade.storage.TaskAttemptRepository
import com.ade.storage.TaskRepository
import org.springframework.stereotype.Component

// 에이전트마다 어디에서 쓰는지 읽는다. 에이전트는 서버에 하나씩이지만 프로젝트는 아니다. 보는 사람의 작업 공간에 있는 것만 센다.
@Component
class AgentReachReader(
    private val agentReader: AgentReader,
    private val projectCatalog: ProjectCatalog,
    private val projectRepository: ProjectRepository,
    private val autoMergeRepository: AutoMergeRepository,
    private val taskRepository: TaskRepository,
    private val taskAttemptRepository: TaskAttemptRepository,
    private val analysisRepository: AnalysisRepository,
) {
    // 등록한 에이전트의 이름마다. workspaceId가 없으면(ade.mode=local) 모두 센다.
    fun readAll(workspaceId: WorkspaceId?): Map<String, AgentReach> {
        val projects: Map<ProjectId, Project>? = workspaceId?.let { id -> projectRepository.findAll(id).associateBy { it.id } }
        val duties: List<Pair<RepositoryRef, Map<RepositoryDuty, String>>> = projectCatalog.findAll()
            .filter { projects == null || projects[it.projectId].let { project -> project != null && project.state != ProjectState.ARCHIVED } }
            .map { it.ref to dutiesOf(it) }
        // 옮기지 않은 옛 기록(프로젝트가 없는 것)은 worker가 꺼내지 않는다.
        fun isVisible(projectId: ProjectId?): Boolean = projects == null || projectId in projects
        val tasks: Map<String?, Int> = countTasks { isVisible(it.projectId) }
        val analyses: Map<String, Int> = analysisRepository.find(AnalysisStatus.QUEUED).filter { isVisible(it.projectId) }.groupingBy { it.agentName }.eachCount()
        val agents: List<AgentProfile> = agentReader.readAll().map { it.profile }
        return agents.associate { agent ->
            agent.name to AgentReach(
                repositories = duties.mapNotNull { (repository, names) -> names.filterValues { it == agent.name }.keys.takeIf { it.isNotEmpty() }?.let { RepositoryDuties(repository, it.toList()) } },
                fallbackOf = agents.filter { it.fallback == agent.name }.map { it.name },
                plansGoals = workspaceId != null && agent.name == GoalPlannerRegistrar.PLANNER,
                queuedTasks = tasks[agent.name] ?: 0,
                queuedAnalyses = analyses[agent.name] ?: 0,
            )
        }
    }

    private fun dutiesOf(repository: TargetRepository): Map<RepositoryDuty, String> = listOfNotNull(
        (repository.agent ?: agentReader.defaults.taskFor(repository.name))?.let { RepositoryDuty.TASK to it },
        (repository.analyst ?: agentReader.defaults.analysis)?.let { RepositoryDuty.ANALYSIS to it },
        repository.projectId?.let { autoMergeRepository.findPolicy(it) }?.takeIf { it.mode != ReviewMode.OFF }?.reviewer?.let { RepositoryDuty.MERGE_REVIEW to it },
    ).toMap()

    // 작업은 시작할 때의 마지막 버전을 쓴다(TaskClaimer). agent가 이미 끝나 검증부터 이어 가는 것은 에이전트를 다시 실행하지 않아 뺀다.
    private fun countTasks(isVisible: (Task) -> Boolean): Map<String?, Int> {
        val resumable: Set<TaskId> = taskAttemptRepository.findResumable()
        // 에이전트를 적지 않은 작업은 저장소의 설정을 읽어야 안다. 저장소마다 한 번만 읽는다.
        val byRepository: MutableMap<Pair<ProjectId?, String>, String?> = mutableMapOf()
        fun nameOf(task: Task): String? = task.agentName ?: byRepository.getOrPut(task.projectId to task.repo) { agentReader.nameOf(task) }
        return taskRepository.find(TaskStatus.QUEUED).filter { it.id !in resumable && isVisible(it) }.groupingBy { agentReader.findReviewer(it) ?: nameOf(it) }.eachCount()
    }
}
