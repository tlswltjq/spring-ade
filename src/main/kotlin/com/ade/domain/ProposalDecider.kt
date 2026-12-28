package com.ade.domain

import com.ade.storage.AnalysisRepository
import com.ade.storage.TaskRepository
import java.time.Clock
import java.time.Instant
import org.springframework.stereotype.Component
import org.springframework.transaction.support.TransactionTemplate

// 사람이 고른 제안을 작업으로 맡기거나 버린다. 무엇을 정했는지는 처음 한 번만 적는다.
// 같은 것을 다시 요청하면 앞의 결과를 돌려주고, 다르게 요청하면 ProposalAlreadyDecidedException이다.
@Component
class ProposalDecider(
    private val analysisReader: AnalysisReader,
    private val analysisRepository: AnalysisRepository,
    private val projectCatalog: ProjectCatalog,
    private val agentReader: AgentReader,
    private val taskSubmitter: TaskSubmitter,
    private val taskRepository: TaskRepository,
    private val taskSequencer: TaskSequencer,
    private val transactionTemplate: TransactionTemplate,
    private val clock: Clock,
) {
    // scope나 instruction이 null이면 제안의 것을 그대로 쓴다. agentName이 null이면 기본 에이전트다. after가 null이면 제안의 순서대로 기다리고, 적었으면 그 대신 그 작업들을 기다린다.
    // 트랜잭션을 열지 않는다. 작업의 저장과 제안에 적는 것을 TaskSubmitter가 한 트랜잭션으로 묶는다.
    fun accept(id: AnalysisId, number: Int, scope: String?, instruction: String?, agentName: String?, after: List<TaskId>?): Submission {
        val record: AnalysisRecord = analysisReader.read(id)
        val analysis: Analysis = record.analysis
        val found: ProposalRecord = record.find(number)
        val chosenScope: String? = scope ?: found.proposal.scope
        val chosenInstruction: String = record.instructionOf(found.proposal, instruction)
        // 그 뒤에 설정이 바뀌었어도 앞의 결과를 돌려준다. 저장소와 에이전트를 확인하기 전에 본다.
        found.decision?.let { return acceptedBefore(it, chosenScope, chosenInstruction, agentName, after) }
        // 답은 한번 정하면 바뀌지 않아, 잠그지 않고 읽어도 된다.
        if (record.unanswered) throw QuestionsUnansweredException()
        val excess: Int = record.excessOf(found.proposal, instruction)
        if (excess > 0) throw InstructionTooLongException(excess)

        val repository: TargetRepository = projectCatalog.getReady(analysis.repository)
        val order = TaskOrder(repository, analysis.issueNumber, chosenScope, chosenInstruction, agentReader.resolveName(repository, agentName), after ?: listOfNotNull(findPriorTask(record, found)))
        val same: Boolean = chosenScope == found.proposal.scope && (instruction == null || instruction == found.proposal.instruction)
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
            acceptedBefore(checkNotNull(analysisReader.read(id).find(number).decision), chosenScope, chosenInstruction, agentName, after)
        }
    }

    // shown은 버리면 순서가 어떻게 바뀌는지 사람이 보고 누른 것이다. 그사이 달라졌으면 버리지 않고 DiscardEffectChangedException이다. null이면 견주지 않는다.
    fun discard(id: AnalysisId, number: Int, shown: DiscardEffect? = null) = transactionTemplate.executeWithoutResult {
        // 견준 뒤에 다른 제안이 정해지지 않게, 읽기 전에 그 분석의 제안을 모두 잠근다. 여기서는 더 잠그는 것이 없어 맡기는 쪽과 서로를 기다리지 않는다.
        analysisRepository.lockProposals(id)
        val record: AnalysisRecord = analysisReader.read(id)
        val found: ProposalRecord = record.find(number)
        when {
            found.decision?.type == ProposalDecisionType.DISCARDED -> {}
            found.decision != null -> throw ProposalAlreadyDecidedException()
            shown != null && shown != record.findDiscardEffect(found) -> throw DiscardEffectChangedException()
            else -> decide(id, number, ProposalDecision(ProposalDecisionType.DISCARDED, taskId = null, Instant.now(clock)))
        }
    }

    private fun AnalysisRecord.find(number: Int): ProposalRecord = proposals.find { it.number == number } ?: throw ProposalNotFoundException()

    // 먼저 할 제안을 맡겨서 만들어진 작업. 기다릴 것이 없으면 null이다. 정한 것은 바뀌지 않아, 잠그지 않고 읽어도 된다.
    private fun findPriorTask(record: AnalysisRecord, proposal: ProposalRecord): TaskId? {
        val prior: ProposalRecord = record.findPrior(proposal) ?: return null
        return (prior.decision ?: throw PriorProposalUndecidedException()).taskId
    }

    private fun decide(id: AnalysisId, number: Int, decision: ProposalDecision) {
        if (!analysisRepository.decide(id, number, decision)) throw ProposalAlreadyDecidedException()
    }

    // 작업이 이미 끝났어도 새로 만들지 않는다. 에이전트와 순서는 적었을 때만 비교한다. 기본 에이전트는 그사이 바뀌었을 수 있다.
    private fun acceptedBefore(decision: ProposalDecision, scope: String?, instruction: String, agentName: String?, after: List<TaskId>?): Submission {
        val task: Task = decision.taskId?.let { taskRepository.find(it) } ?: throw ProposalAlreadyDecidedException()
        val same: Boolean = task.scope == scope && task.instruction == instruction && (agentName == null || agentReader.nameOf(task) == agentName) && (after == null || taskSequencer.isSameOrder(after, task.after))
        if (!same) throw ProposalAlreadyDecidedException()
        return Submission(task, created = false)
    }
}
