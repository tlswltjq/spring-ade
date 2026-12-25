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
    // scope나 instruction이 null이면 제안의 것을 그대로 쓴다. agentName이 null이면 기본 에이전트다. after가 null이면 제안의 순서대로 기다린다.
    // 트랜잭션을 열지 않는다. 작업의 저장과 제안에 적는 것을 TaskSubmitter가 한 트랜잭션으로 묶는다.
    fun accept(id: AnalysisId, number: Int, scope: String?, instruction: String?, agentName: String?, after: TaskId?): Submission {
        val record: AnalysisRecord = analysisReader.read(id)
        val analysis: Analysis = record.analysis
        val found: ProposalRecord = record.find(number)
        val chosenScope: String? = scope ?: found.proposal.scope
        val chosenInstruction: String = withAnswers(instruction, found.proposal.instruction, record.questions)
        // 그 뒤에 설정이 바뀌었어도 앞의 결과를 돌려준다. 저장소와 에이전트를 확인하기 전에 본다.
        found.decision?.let { return acceptedBefore(it, chosenScope, chosenInstruction, agentName, after) }
        // 답은 한번 정하면 바뀌지 않아, 잠그지 않고 읽어도 된다.
        if (record.questions.any { it.answer == null }) throw QuestionsUnansweredException()
        if (chosenInstruction.length > TaskOrder.MAX_INSTRUCTION_LENGTH) throw InstructionTooLongException()

        val order = TaskOrder(targetRepositories.get(analysis.repo), analysis.issueNumber, chosenScope, chosenInstruction, agentReader.resolveName(agentName), after ?: findPriorTask(record, found))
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

    fun discard(id: AnalysisId, number: Int) {
        analysisReader.read(id).find(number)
        try {
            decide(id, number, ProposalDecision(ProposalDecisionType.DISCARDED, taskId = null, Instant.now(clock)))
        } catch (e: ProposalAlreadyDecidedException) {
            if (analysisReader.read(id).find(number).decision?.type != ProposalDecisionType.DISCARDED) throw e
        }
    }

    private fun AnalysisRecord.find(number: Int): ProposalRecord = proposals.find { it.number == number } ?: throw ProposalNotFoundException()

    // 먼저 할 제안을 맡겨서 만들어진 작업. 그 제안을 버렸으면, 그것이 기다리려던 제안을 기다린다. 남은 것이 없으면 null이다.
    // 정한 것은 바뀌지 않아, 잠그지 않고 읽어도 된다.
    private fun findPriorTask(record: AnalysisRecord, proposal: ProposalRecord): TaskId? {
        val prior: ProposalRecord = proposal.proposal.after?.let { record.find(it) } ?: return null
        val decision: ProposalDecision = prior.decision ?: throw PriorProposalUndecidedException()
        return if (decision.type == ProposalDecisionType.DISCARDED) findPriorTask(record, prior) else decision.taskId
    }

    // edited는 사람이 고친 지시다. 답을 바꾸고 싶으면 여기에 적으므로, 앞서 한 답보다 이것을 따르게 한다.
    private fun withAnswers(edited: String?, proposed: String, questions: List<QuestionRecord>): String {
        val instruction: String = edited ?: proposed
        if (questions.isEmpty()) return instruction
        val title: String = if (instruction == proposed) "사람이 정한 것:" else "사람이 앞서 정한 것. 위의 지시와 다르면 위의 지시를 따른다:"
        val answers: String = questions.joinToString("\n") { "- ${it.question.text}\n  답: ${it.answer?.text}" }
        return "$instruction\n\n$title\n$answers"
    }

    private fun decide(id: AnalysisId, number: Int, decision: ProposalDecision) {
        if (!analysisRepository.decide(id, number, decision)) throw ProposalAlreadyDecidedException()
    }

    // 작업이 이미 끝났어도 새로 만들지 않는다. 에이전트와 순서는 적었을 때만 비교한다. 기본 에이전트는 그사이 바뀌었을 수 있다.
    private fun acceptedBefore(decision: ProposalDecision, scope: String?, instruction: String, agentName: String?, after: TaskId?): Submission {
        val task: Task = decision.taskId?.let { taskRepository.find(it) } ?: throw ProposalAlreadyDecidedException()
        val same: Boolean = task.scope == scope && task.instruction == instruction && (agentName == null || agentReader.nameOf(task) == agentName) && (after == null || task.after == after)
        if (!same) throw ProposalAlreadyDecidedException()
        return Submission(task, created = false)
    }
}
