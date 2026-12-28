package com.ade.domain

import com.ade.storage.AgentRepository
import com.ade.storage.TaskFixRepository
import org.springframework.stereotype.Component

// 등록한 에이전트를 읽는다.
@Component
class AgentReader(
    private val agentRepository: AgentRepository,
    private val projectCatalog: ProjectCatalog,
    private val taskFixRepository: TaskFixRepository,
    // 설정한 기본 에이전트. 프로젝트의 설정에 적은 것이 이보다 먼저다.
    val defaults: DefaultAgents,
) {
    // 에이전트마다 마지막 버전. 이름 순서다.
    fun readAll(): List<RegisteredAgent> = agentRepository.findAllLatest()

    // 한 에이전트의 모든 버전. 새 것부터다.
    fun readVersions(name: String): List<RegisteredAgent> = agentRepository.findVersions(name).ifEmpty { throw AgentNotFoundException() }

    // 작업을 맡길 때 적은 이름. 적지 않았으면 그 저장소의 기본 에이전트다. 등록되어 있지 않으면 AgentNotRegisteredException, 작업을 맡지 않는 실행기거나 코드를 고칠 도구가 없으면 AgentNotSuitableException이다.
    fun resolveName(repository: TargetRepository, requested: String?): String =
        readFor(AgentWork.TASK, requested ?: repository.agent ?: defaults.taskFor(repository.name) ?: throw AgentNotRegisteredException()).profile.name

    // 분석을 맡을 에이전트의 마지막 버전. 등록되어 있지 않으면 AgentNotRegisteredException, 분석을 맡지 않는 실행기면 AgentNotSuitableException이다.
    fun readForAnalysis(name: String): RegisteredAgent = readFor(AgentWork.ANALYSIS, name)

    // 이슈의 댓글로 시작한 분석을 맡을 에이전트. 설정하지 않았으면 등록되어 있지 않은 것과 같다.
    fun readDefaultForAnalysis(repository: TargetRepository): RegisteredAgent = readForAnalysis(repository.analyst ?: defaults.analysis ?: throw AgentNotRegisteredException())

    // 그 작업을 맡을 에이전트의 이름. 기본 에이전트를 설정하지 않았으면 없을 수 있다.
    fun nameOf(task: Task): String? = task.agentName ?: projectCatalog.findFor(task)?.agent ?: defaults.taskFor(task.repo)

    // 그 분석의 제안을 맡길 때 고르지 않으면 맡을 에이전트의 이름. 설정하지 않았으면 없다.
    // 제안을 맡기는 작업은 분석할 때가 아니라 지금의 설정을 따른다.
    fun defaultFor(analysis: Analysis): String? {
        val repository: TargetRepository? = projectCatalog.findAll().find { it.ref.key == analysis.repository.key }
        return repository?.agent ?: defaults.taskFor(analysis.repo)
    }

    // 그 작업을 맡을 수 있는 에이전트의 마지막 버전. 맡긴 에이전트가 처음이고, 그 뒤는 앞의 것이 실행할 수 없을 때 이어 맡을(fallback) 차례다.
    // 맡긴 에이전트가 등록되어 있지 않으면 비어 있다. 에이전트를 적지 않은 옛 작업은 접수한 뒤에 바뀐 기본 에이전트가 맡는다. 그것이 작업을 맡지 않는 실행기여도 비어 있다.
    // 접수하거나 이어 맡게 한 뒤에 도구를 빼 코드를 고칠 수 없게 된 에이전트는 건너뛴다. 코드를 고치지 않는 일(PLAN)이면 가리지 않는다.
    // 병합 전 리뷰는 정해 둔 에이전트만 맡는다. fallback을 따라가면 코드를 쓴 에이전트가 자기 것을 리뷰할 수 있다.
    fun findAllFor(task: Task): List<RegisteredAgent> {
        val reviewer: String = findReviewer(task) ?: return nameOf(task)?.let { findChain(it) }.orEmpty().filter { !needsCodeChange(task) || it.profile.canChangeCode }
        return listOfNotNull(findForTask(reviewer))
    }

    // 지금 하는 일이 병합 전 리뷰면 그것을 맡을 에이전트의 이름. 아니면 null이다.
    fun findReviewer(task: Task): String? =
        if (task.fixNumber == 0) null else (taskFixRepository.findAll(task.id).find { it.number == task.fixNumber }?.cause as? FixCause.MergeReview)?.reviewer

    // 그 일을 맡긴 에이전트가 등록되어 있고 작업용 실행기를 쓰는지. TurnSql의 UNREGISTERED와 같아야 한다. 도구 때문에 맡지 못하는 것도 등록은 되어 있다.
    fun isRegistered(task: Task): Boolean = findMissing(task) == null

    // 그 일을 맡을 에이전트가 없으면 그 에이전트. 있으면(isRegistered) null이다.
    fun findMissing(task: Task): MissingAgent? {
        val name: String = findReviewer(task) ?: nameOf(task) ?: return MissingAgent(name = null, isAnalyst = false)
        if (findForTask(name) != null) return null
        return MissingAgent(name, isAnalyst = agentRepository.findLatest(name) != null)
    }

    // 지금 하는 일이 코드를 고치는 일인지. 병합 전 리뷰와 Goal을 나누는 일은 읽기만 한다.
    fun needsCodeChange(task: Task): Boolean = task.kind == TaskKind.CHANGE && findReviewer(task) == null

    // 작업용 실행기를 쓰는 에이전트의 마지막 버전. 읽기만 하는 것도 있다. 등록되어 있지 않거나 작업을 맡지 않는 실행기면 null이다.
    fun findForTask(name: String): RegisteredAgent? = agentRepository.findLatest(name)?.takeIf { it.profile.executor.work == AgentWork.TASK }

    // 그 이름부터 fallback을 따라간다. 등록할 때 막지만, 동시에 등록하면 돌고 도는 연결이 생길 수 있다. 본 이름이 다시 나오면 멈춘다.
    fun findChain(name: String): List<RegisteredAgent> {
        val chain: MutableMap<String, RegisteredAgent> = linkedMapOf()
        var next: String? = name
        while (next != null && next !in chain) {
            val agent: RegisteredAgent = findForTask(next) ?: break
            chain[next] = agent
            next = agent.profile.fallback
        }
        return chain.values.toList()
    }

    private fun readFor(work: AgentWork, name: String): RegisteredAgent {
        val agent: RegisteredAgent = agentRepository.findLatest(name) ?: throw AgentNotRegisteredException()
        if (!agent.profile.takes(work)) throw AgentNotSuitableException()
        return agent
    }
}

// 작업을 맡을 수 없는, 맡기기로 한 에이전트.
class MissingAgent(
    // 기본 에이전트를 설정하지 않았으면 없다.
    val name: String?,
    // 등록했지만 분석만 하는 실행기를 쓴다. 실행기는 바꿀 수 없어, 같은 이름으로는 풀리지 않는다.
    val isAnalyst: Boolean,
)
