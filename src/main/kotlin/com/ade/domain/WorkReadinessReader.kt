package com.ade.domain

import com.ade.storage.ProjectRepository
import org.springframework.stereotype.Component

// 작업이나 분석을 맡길 수 있는지 판단한다. 그것을 말하는 화면은 모두 이것을 쓴다.
// 지금 비어 있는 자원이 있는지는 보지 않는다. 비어 있지 않으면 기다렸다가 실행한다.
@Component
class WorkReadinessReader(
    private val agentReader: AgentReader,
    private val agentResources: AgentResources,
    private val projectRepository: ProjectRepository,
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
        val stuck: Set<String> = agents.values.filterNot { canRun(it, all, work) }.map { it.profile.name }.toSet()
        val obstacle: WorkObstacle? = when {
            !isProjectReady -> WorkObstacle.PROJECT_NOT_READY
            agents.isEmpty() -> WorkObstacle.NO_AGENT
            stuck.size == agents.size -> WorkObstacle.NO_RESOURCE
            else -> null
        }
        return WorkReadiness(work, obstacle, agents.keys.toList(), stuck, chosen ?: serverDefault, isServerDefault = chosen == null, readOnly = all.keys - agents.keys)
    }

    // 등록한 뒤에 자원의 설정이 바뀌면 실행할 수 없다. 이어 맡을(fallback) 에이전트가 실행할 수 있으면 된다. 코드를 고칠 도구가 없는 것은 건너뛴다(AgentReader.findAllFor). 돌고 도는 연결이 있어도 에이전트의 수만큼만 따라간다.
    private fun canRun(agent: RegisteredAgent, all: Map<String, RegisteredAgent>, work: AgentWork): Boolean = try {
        agentResources.candidatesOfEach(generateSequence(agent) { it.profile.fallback?.let { name -> all[name] } }.take(all.size).filter { it.profile.takes(work) }.toList())
        true
    } catch (_: AgentRejectedException) {
        false
    }
}
