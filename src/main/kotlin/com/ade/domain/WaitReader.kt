package com.ade.domain

import com.ade.storage.PullRequestRepository
import com.ade.storage.RestorationRepository
import com.ade.storage.TaskRepository
import java.time.Clock
import java.time.Instant
import org.springframework.beans.factory.ObjectProvider
import org.springframework.stereotype.Component

// 기다리는 작업이나 분석이 무엇을 기다리는지 읽는다. 저장해 둔 것이 아니라 지금 고른다면 어떻게 될지를 본다.
@Component
class WaitReader(
    private val agentReader: AgentReader,
    private val projectGate: ProjectGate,
    private val goalGate: GoalGate,
    private val taskRepository: TaskRepository,
    private val pullRequestRepository: PullRequestRepository,
    private val priorTaskReader: PriorTaskReader,
    private val restorationRepository: RestorationRepository,
    private val agentResources: AgentResources,
    private val resourceReader: ResourceReader,
    private val resourceChooser: ResourceChooser,
    // worker를 끈 서버에는 없다. 그 서버는 작업을 실행하지 않는다.
    private val workspaceManager: ObjectProvider<WorkspaceManager>,
    private val diskGuard: ObjectProvider<DiskGuard>,
    private val clock: Clock,
) {
    // 기다리는 작업이 아니거나, 지금 실행할 수 있어 차례만 기다리면 null이다.
    fun find(history: TaskHistory): TaskWait? {
        if (history.task.status != TaskStatus.QUEUED) return null
        projectGate.findHold(history.task.repository)?.let { return TaskWait(agentReader.findAllFor(history.task).isNotEmpty(), emptyList(), hold = it) }
        goalGate.findHold(history.task)?.let { return TaskWait(agentReader.findAllFor(history.task).isNotEmpty(), emptyList(), goal = it) }
        if (restorationRepository.isUnconfirmed(history.task.id)) return TaskWait(agentReader.findAllFor(history.task).isNotEmpty(), emptyList(), isRestored = true)
        if (taskRepository.isBlocked(history.task.id)) {
            val prior: Task? = history.task.after?.let { taskRepository.find(it) }
            val state: PullRequestState? = prior?.let { pullRequestRepository.find(it.id)?.state }
            val blocker: PriorTask? = priorTaskReader.findBlockers(listOf(history.task))[history.task.id]
            return TaskWait(agentReader.findAllFor(history.task).isNotEmpty(), emptyList(), prior?.let { PriorTask(it, state) }, stoppedBy = blocker?.takeIf { it.isStopped }, front = blocker)
        }
        diskGuard.ifAvailable?.findShortage()?.let { return TaskWait(agentReader.findAllFor(history.task).isNotEmpty(), emptyList(), disk = it) }
        // agent가 이미 끝났고 작업 공간이 남아 있으면 자원 없이 검증부터 이어 간다(TaskClaimer).
        if (history.attempts.lastOrNull()?.isReusableFor(history.task) == true && workspaceManager.ifAvailable?.exists(history.task) != false) return null
        val agents: List<RegisteredAgent> = agentReader.findAllFor(history.task).ifEmpty { return TaskWait(agentRegistered = false, emptyList(), readOnlyAgent = findReadOnly(history.task)) }
        return find(agents)
    }

    private fun findReadOnly(task: Task): String? = agentReader.nameOf(task)?.takeIf { agentReader.findForTask(it)?.profile?.canChangeCode == false }

    // 기다리는 분석이 아니거나, 지금 실행할 수 있어 차례만 기다리면 null이다. 분석은 등록된 에이전트로만 접수한다.
    fun find(analysis: Analysis): TaskWait? {
        if (analysis.status != AnalysisStatus.QUEUED) return null
        projectGate.findHold(analysis.repository)?.let { return TaskWait(agentRegistered = true, emptyList(), hold = it) }
        diskGuard.ifAvailable?.findShortage()?.let { return TaskWait(agentRegistered = true, emptyList(), disk = it) }
        return find(listOf(agentReader.readForAnalysis(analysis.agentName)))
    }

    private fun find(agents: List<RegisteredAgent>): TaskWait? {
        val candidates: Map<RegisteredAgent, List<AgentResource>> = try {
            agentResources.candidatesOfEach(agents)
        } catch (e: AgentRejectedException) {
            // 꺼낼 때 FAILED로 끝난다(TaskClaimer, AnalysisClaimer).
            return null
        }
        val now: Instant = Instant.now(clock)
        val choices: List<ResourceChoice> = candidates.map { (agent, resources) -> resourceChooser.choose(agent.profile, resources.map { resourceReader.read(it) }, now) }
        if (choices.any { it.resource != null }) return null
        // 이어 맡을 에이전트가 같은 자원을 쓸 수 있다. 이유까지 같으면 한 번만 보여 준다.
        return TaskWait(agentRegistered = true, choices.flatMap { it.unavailable }.distinctBy { it.resource.name to it.reason })
    }
}

// 작업이나 분석이 실행되지 못하고 기다리는 이유.
class TaskWait(
    // 맡을 에이전트가 등록되어 있는지. 기본 에이전트가 맡을 작업인데 아직 등록하지 않았거나, 실행기가 작업을 맡지 않거나, 코드를 고칠 도구가 없으면 false다.
    val agentRegistered: Boolean,
    // 맡을 에이전트와 이어 맡을 에이전트가 쓸 수 있는 자원과, 저마다 지금 쓸 수 없는 이유.
    val resources: List<UnavailableResource>,
    // 먼저 끝나야 하는데 아직 끝나지 않은 작업. 이것이 있으면 자원은 아직 보지 않는다.
    val after: PriorTask? = null,
    // 앞의 작업이나 그 앞의 작업이 실패하거나 PR이 닫혀 멈춰 있으면 그 작업. 사람이 손대야 이어진다.
    val stoppedBy: PriorTask? = null,
    // 백업에서 되살린 작업이라, 이미 연 PR이 있는지 GitHub에서 확인하기를 기다린다. true면 나머지는 아직 보지 않는다.
    val isRestored: Boolean = false,
    // 디스크가 모자라 새로 시작하지 않는다. 이것이 있으면 자원은 아직 보지 않는다.
    val disk: DiskShortage? = null,
    // 프로젝트가 일을 맡지 않는다. 이것이 있으면 나머지는 아직 보지 않는다.
    val hold: ProjectHold? = null,
    // 앞의 작업도 다른 작업을 기다리면 그 맨 앞의 작업. after가 있으면 있다.
    val front: PriorTask? = null,
    // 속한 Goal이 멈췄거나 상한에 닿았다. 이것이 있으면 나머지는 아직 보지 않는다.
    val goal: GoalHold? = null,
    // 맡긴 에이전트에 코드를 고칠 도구가 없어 맡을 수 없으면 그 이름.
    val readOnlyAgent: String? = null,
)

class TaskDetail(
    val history: TaskHistory,
    val wait: TaskWait?,
    // 아직 열지 않았으면 없다.
    val pullRequest: PullRequest?,
    // 연 PR을 고친 기록. 번호 순서다.
    val fixes: List<TaskFix>,
    // 자동 병합을 켠 프로젝트의 PR이거나 서버가 병합했으면 있다.
    val autoMerge: AutoMergeState?,
    // 이슈의 제목. 아직 읽지 않았거나 GitHub에 없으면 없다.
    val title: String?,
    // 프로젝트가 일을 맡지 않는 이유. 맡고 있으면 없다.
    val hold: ProjectHold? = null,
    // Goal을 이슈로 나누는 작업인데 다시 해도 쓸 곳이 없다. 다시 맡길 수 없다(TaskRetrier).
    val isPlanOver: Boolean = false,
)
