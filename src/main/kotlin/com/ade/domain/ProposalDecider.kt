package com.ade.domain

import com.ade.storage.AnalysisRepository
import com.ade.storage.TaskRepository
import java.time.Clock
import java.time.Instant
import org.springframework.stereotype.Component

// 사람이 고른 제안을 작업으로 맡기거나 버린다. 무엇을 정했는지는 처음 한 번만 적는다.
// 같은 것을 다시 요청하면 앞의 결과를 돌려주고, 다르게 요청하면 ProposalAlreadyDecidedException이다.
@Component
class ProposalDecider(
    private val analysisReader: AnalysisReader,
    private val analysisRepository: AnalysisRepository,
    private val targetRepositories: TargetRepositories,
    private val agentReader: AgentReader,
    private val taskSubmitter: TaskSubmitter,
    private val taskRepository: TaskRepository,
    private val clock: Clock,
) {
    // scope나 instruction이 null이면 제안의 것을 그대로 쓴다. agentName이 null이면 기본 에이전트다.
    // 트랜잭션을 열지 않는다. 작업의 저장과 제안에 적는 것을 TaskSubmitter가 한 트랜잭션으로 묶는다.
    fun accept(id: AnalysisId, number: Int, scope: String?, instruction: String?, agentName: String?): Submission {
        val analysis: Analysis = analysisReader.read(id).analysis
        val found: ProposalRecord = find(id, number)
        val chosenScope: String? = scope ?: found.proposal.scope
        val chosenInstruction: String = instruction ?: found.proposal.instruction
        // 그 뒤에 설정이 바뀌었어도 앞의 결과를 돌려준다. 저장소와 에이전트를 확인하기 전에 본다.
        found.decision?.let { return acceptedBefore(it, chosenScope, chosenInstruction, agentName) }

        val order = TaskOrder(targetRepositories.get(analysis.repo), analysis.issueNumber, chosenScope, chosenInstruction, agentReader.resolveName(agentName), after = null)
        val same: Boolean = chosenScope == found.proposal.scope && chosenInstruction == found.proposal.instruction
        val type: ProposalDecisionType = if (same) ProposalDecisionType.ACCEPTED else ProposalDecisionType.EDITED
        return try {
            taskSubmitter.submit(
                order,
                // 작업을 넣기 전에 제안을 잠근다. 넣은 뒤에 이미 정해진 것을 알고 되돌리면, 같은 범위에 넣으려던 다른 요청들이 deadlock에 걸린다.
                before = { if (!analysisRepository.lockUndecided(id, number)) throw ProposalAlreadyDecidedException() },
                after = { task -> decide(id, number, ProposalDecision(type, task.id, Instant.now(clock))) },
            )
        } catch (_: ProposalAlreadyDecidedException) {
            // 읽은 뒤에 다른 요청이 먼저 정했다.
            acceptedBefore(checkNotNull(find(id, number).decision), chosenScope, chosenInstruction, agentName)
        }
    }

    fun discard(id: AnalysisId, number: Int) {
        find(id, number)
        try {
            decide(id, number, ProposalDecision(ProposalDecisionType.DISCARDED, taskId = null, Instant.now(clock)))
        } catch (e: ProposalAlreadyDecidedException) {
            if (find(id, number).decision?.type != ProposalDecisionType.DISCARDED) throw e
        }
    }

    private fun find(id: AnalysisId, number: Int): ProposalRecord =
        analysisReader.read(id).proposals.find { it.number == number } ?: throw ProposalNotFoundException()

    private fun decide(id: AnalysisId, number: Int, decision: ProposalDecision) {
        if (!analysisRepository.decide(id, number, decision)) throw ProposalAlreadyDecidedException()
    }

    // 작업이 이미 끝났어도 새로 만들지 않는다. 에이전트는 적었을 때만 비교한다. 기본 에이전트는 그사이 바뀌었을 수 있다.
    private fun acceptedBefore(decision: ProposalDecision, scope: String?, instruction: String, agentName: String?): Submission {
        val task: Task = decision.taskId?.let { taskRepository.find(it) } ?: throw ProposalAlreadyDecidedException()
        if (task.scope != scope || task.instruction != instruction || (agentName != null && agentReader.nameOf(task) != agentName)) throw ProposalAlreadyDecidedException()
        return Submission(task, created = false)
    }
}
