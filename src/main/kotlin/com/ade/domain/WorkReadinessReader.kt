package com.ade.domain

import com.ade.storage.ProjectRepository
import java.math.BigDecimal
import java.time.Clock
import java.time.Instant
import org.springframework.stereotype.Component

// 작업이나 분석을 맡길 수 있는지 판단한다. 그것을 말하는 화면은 모두 이것을 쓴다.
// 지금 비어 있는 자원이 있는지는 보지 않는다. 비어 있지 않으면 기다렸다가 실행한다. 기간이 끝났거나 예산을 다 쓴 것은 기다려도 풀리지 않아 본다.
@Component
class WorkReadinessReader(
    private val agentReader: AgentReader,
    private val agentResources: AgentResources,
    private val resourceReader: ResourceReader,
    private val projectRepository: ProjectRepository,
    private val taskBudgetPolicy: TaskBudgetPolicy,
    private val clock: Clock,
) {
    fun read(project: Project, work: AgentWork): WorkReadiness {
        val settings: ProjectSettings? = project.activeRevisionId?.let { projectRepository.findRevision(it) }?.settings
        val (chosen: String?, serverDefault: String?) = when (work) {
            AgentWork.TASK -> settings?.agent to agentReader.defaults.taskFor(project.repository.name)
            AgentWork.ANALYSIS -> settings?.analyst to agentReader.defaults.analysis
        }
        return judge(work, project.state == ProjectState.READY, chosen, serverDefault)
    }

    // 프로젝트 하나를 정하지 않고, 서버의 에이전트와 자원으로 분석할 수 있는지만 본다. hasReadyProject는 일을 맡는 프로젝트나 저장소가 있는지다.
    fun readForAnalysis(hasReadyProject: Boolean): WorkReadiness = judge(AgentWork.ANALYSIS, hasReadyProject, chosen = null, agentReader.defaults.analysis)

    private fun judge(work: AgentWork, isProjectReady: Boolean, chosen: String?, serverDefault: String?): WorkReadiness {
        val all: Map<String, RegisteredAgent> = agentReader.readAll().filter { it.profile.executor.work == work }.associateBy { it.profile.name }
        val agents: Map<String, RegisteredAgent> = all.filterValues { it.profile.takes(work) }
        // 에이전트끼리 같은 자원을 쓴다. 한 번만 읽는다.
        val states: MutableMap<String, ResourceState> = mutableMapOf()
        val now: Instant = Instant.now(clock)
        val problems: Map<String, WorkObstacle> = agents.mapNotNull { (name, agent) ->
            findProblem(agent, all, work, now) { states.getOrPut(it.name) { resourceReader.read(it) } }?.let { name to it }
        }.toMap()
        val over: Set<String> = problems.filterValues { it == WorkObstacle.RESOURCE_OVER }.keys
        val obstacle: WorkObstacle? = when {
            !isProjectReady -> WorkObstacle.PROJECT_NOT_READY
            agents.isEmpty() -> WorkObstacle.NO_AGENT
            problems.size < agents.size -> null
            // 자원이 아예 없는 에이전트도 있을 수 있지만, 있는 자원을 다시 쓰게 하는 것이 먼저다.
            else -> if (over.isEmpty()) WorkObstacle.NO_RESOURCE else WorkObstacle.RESOURCE_OVER
        }
        return WorkReadiness(work, obstacle, agents.keys.toList(), problems.keys, chosen ?: serverDefault, isServerDefault = chosen == null, readOnly = all.keys - agents.keys, over = over)
    }

    // 맡겨도 실행할 수 없는 이유(NO_RESOURCE, RESOURCE_OVER). 실행할 수 있으면 null이다.
    // 등록한 뒤에 자원의 설정이 바뀌면 실행할 수 없다. 이어 맡을(fallback) 에이전트가 실행할 수 있으면 된다. 코드를 고칠 도구가 없는 것은 건너뛴다(AgentReader.findAllFor). 돌고 도는 연결이 있어도 에이전트의 수만큼만 따라간다.
    private fun findProblem(agent: RegisteredAgent, all: Map<String, RegisteredAgent>, work: AgentWork, now: Instant, stateOf: (AgentResource) -> ResourceState): WorkObstacle? {
        val chain: List<RegisteredAgent> = generateSequence(agent) { it.profile.fallback?.let { name -> all[name] } }.take(all.size).filter { it.profile.takes(work) }.map { limit(it, work) }.toList()
        val candidates: Map<RegisteredAgent, List<AgentResource>> = try {
            agentResources.candidatesOfEach(chain)
        } catch (_: AgentRejectedException) {
            return WorkObstacle.NO_RESOURCE
        }
        val canRun: Boolean = candidates.any { (each, resources) -> resources.any { it.lasts(now, each.profile.timeLimit) && stateOf(it).canAfford(each.profile) } }
        return if (canRun) null else WorkObstacle.RESOURCE_OVER
    }

    // 작업은 작업 하나의 상한까지만 예약한다(TaskClaimer). 새로 맡기는 것을 보므로 아직 쓴 것이 없다.
    private fun limit(agent: RegisteredAgent, work: AgentWork): RegisteredAgent = when (work) {
        AgentWork.TASK -> TaskBudget(taskBudgetPolicy.limitUsd, BigDecimal.ZERO).limit(agent)
        AgentWork.ANALYSIS -> agent
    }
}
