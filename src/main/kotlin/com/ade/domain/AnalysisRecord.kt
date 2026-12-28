package com.ade.domain

import java.math.BigDecimal
import java.time.Instant

// 분석의 id. "ana_" + 16진수 32자.
@JvmInline
value class AnalysisId(val value: String)

// 끊기거나 실패한 분석은 다시 실행하지 않는다. 다시 하려면 새로 맡긴다.
enum class AnalysisStatus {
    // 접수됐고 worker가 꺼내기를 기다린다.
    QUEUED,
    RUNNING,
    // 제안을 냈다. 바꿀 것이 없다는 결과도 여기에 든다.
    SUCCEEDED,
    FAILED,
    // 실행 중에 서버가 멈췄다.
    INTERRUPTED,
    // 사람이 멈췄다.
    CANCELED,
}

// 접수한 분석 하나.
class Analysis(
    val id: AnalysisId,
    val repo: String,
    val issueNumber: Int,
    val agentName: String,
    val status: AnalysisStatus,
    // 취소를 받아 멈추는 중이다. RUNNING일 때만 true일 수 있다.
    val cancelRequested: Boolean,
    val createdAt: Instant,
    // 뜻은 Task의 것과 같다.
    val projectId: ProjectId? = null,
    val revisionId: RevisionId? = null,
) {
    val repository: RepositoryRef get() = RepositoryRef(repo, projectId)
}

// 저장한 분석과 그 결과. 아직 정해지지 않은 값은 없다.
class AnalysisRecord(
    val analysis: Analysis,
    val agentVersion: Int?,
    val model: String?,
    val resourceName: String?,
    // 앞의 에이전트 대신 이어 맡았으면 그 이유. 분석은 이어 맡지 않아, V56 전의 것에만 자원을 고른 이유가 있다.
    val resourceReason: String?,
    val startedAt: Instant?,
    // 읽은 commit.
    val commit: String?,
    val summary: String?,
    val failureReason: String?,
    val modelCalls: Int?,
    val toolCalls: Int?,
    val usage: AgentUsage?,
    // 예산에서 뺀 금액.
    val chargedUsd: BigDecimal?,
    val finishedAt: Instant?,
    // 번호 순서다.
    val questions: List<QuestionRecord>,
    // 번호 순서다.
    val proposals: List<ProposalRecord>,
) {
    // 답하지 않은 질문이 하나라도 있으면 제안을 맡길 수 없다.
    val unanswered: Boolean get() = questions.any { it.answer == null }

    // 그 제안이 병합되기를 기다릴 제안. 버린 제안은 건너뛰고, 그것이 기다리려던 제안을 본다. 기다릴 것이 없으면 null이다.
    fun findPrior(proposal: ProposalRecord): ProposalRecord? {
        val number: Int = proposal.proposal.after ?: return null
        val prior: ProposalRecord = proposals.single { it.number == number }
        return if (prior.decision?.type == ProposalDecisionType.DISCARDED) findPrior(prior) else prior
    }

    // 그 제안을 버리면 뒤의 제안이 기다리는 것이 어떻게 바뀌는지. 바뀌는 것이 없으면 DiscardEffect.NONE이다.
    fun findDiscardEffect(proposal: ProposalRecord): DiscardEffect {
        val followers: List<Int> = proposals.filter { it.decision == null && findPrior(it)?.number == proposal.number }.map { it.number }
        return if (followers.isEmpty()) DiscardEffect.NONE else DiscardEffect(followers, findPrior(proposal)?.number)
    }

    // 제안을 맡길 때 작업에 넘기는 지시. edited는 사람이 고친 지시다. 고치지 않았으면 null이거나 제안의 것과 같다.
    // 화면이 보여 주고 세는 것도 이것이다. 질문에 모두 답한 뒤에 부른다.
    fun instructionOf(proposal: Proposal, edited: String?): String {
        val instruction: String = edited ?: proposal.instruction
        return instruction + answersAfter(isEdited = instruction != proposal.instruction)
    }

    // 지시 뒤에 붙는 질문과 답. 질문이 없었으면 빈 글이다.
    // 답을 바꾸고 싶으면 지시를 고쳐 적으므로, 앞서 한 답보다 고친 지시를 따르게 한다.
    fun answersAfter(isEdited: Boolean): String {
        if (questions.isEmpty()) return ""
        val title: String = if (isEdited) "사람이 앞서 정한 것. 위의 지시와 다르면 위의 지시를 따른다:" else "사람이 정한 것:"
        return "\n\n$title\n" + questions.joinToString("\n") { "- ${it.question.text}\n  답: ${it.answer?.text?.replace("\n", "\n  ")}" }
    }

    // 그대로는 너무 길어 맡길 수 없으면, 지시에서 줄여야 하는 글자 수. 맡길 수 있으면 0이다.
    // 고치지 않은 지시도 줄이려면 고쳐야 하므로, 고쳤을 때 붙는 글로 센다.
    fun excessOf(proposal: Proposal, edited: String?): Int =
        if (instructionOf(proposal, edited).length <= TaskOrder.MAX_INSTRUCTION_LENGTH) 0
        else (edited ?: proposal.instruction).length + answersAfter(isEdited = true).length - TaskOrder.MAX_INSTRUCTION_LENGTH
}

// 제안을 버리면 달라지는 순서. 제안은 번호로 적는다.
data class DiscardEffect(
    // 버린 제안을 기다리려던 제안. 아직 정하지 않은 것만이다.
    val followers: List<Int>,
    // followers가 대신 기다릴 제안. 없으면 기다리지 않는다.
    val next: Int?,
) {
    companion object {
        val NONE = DiscardEffect(emptyList(), next = null)
    }
}

// 저장한 질문.
class QuestionRecord(
    // 1부터 센다.
    val number: Int,
    val question: Question,
    // 사람이 아직 답하지 않았으면 null이다. 한번 답하면 바꾸지 않는다.
    val answer: Answer?,
)

class Answer(
    // 선택지를 골랐으면 그 글이다. 덧붙인 말이 있으면 그 뒤에 있다(AnswerText).
    val text: String,
    val answeredAt: Instant,
) {
    companion object {
        // table의 column에 맞춘다.
        const val MAX_LENGTH = 500
    }
}

// 저장한 제안.
class ProposalRecord(
    // 1부터 센다.
    val number: Int,
    val proposal: Proposal,
    // 사람이 아직 정하지 않았으면 null이다.
    val decision: ProposalDecision?,
)

// 사람이 제안을 어떻게 했는지. 한번 정하면 바꾸지 않는다.
class ProposalDecision(
    val type: ProposalDecisionType,
    // 맡겨서 만들어진 작업. 버렸으면 없다.
    val taskId: TaskId?,
    val decidedAt: Instant,
)

enum class ProposalDecisionType {
    // 그대로 맡겼다.
    ACCEPTED,
    // 범위나 지시를 고쳐서 맡겼다.
    EDITED,
    DISCARDED,
}

class AnalysisDetail(
    val record: AnalysisRecord,
    // 기다리는 분석이 지금 실행될 수 없는 이유. 차례만 기다리면 없다.
    val wait: TaskWait?,
    // 제안을 맡길 때 고르지 않으면 맡을 에이전트. 정해 두지 않았으면 없다.
    val defaultAgent: String?,
    // 제안 없이 질문만 낸 분석이 아니면 없다.
    val answer: AnswerStanding?,
    // 정하지 않은 제안이 있을 때, 같은 이슈에 이 분석과 따로 맡긴 끝나지 않은 일.
    val others: List<WorkOverlap>,
)

// 제안 없이 질문만 낸 분석이 지금 어떤지. 가리는 조건은 ProjectSql.ANSWER_STATE에 있다.
enum class AnswerState {
    // 사람을 기다린다. 답을 적었어도 다시 분석하기 전에는 이어지는 것이 없어 여기에 든다.
    WAITING,
    // 사람이 답하지 않기로 했다. 마음이 바뀌면 그 화면에서 답하고 이어서 분석할 수 있다.
    DISMISSED,
    // 그 뒤에 같은 이슈를 새로 분석했거나 작업으로 맡겼다. 새 분석이 실패하거나 취소되면 앞의 상태로 돌아간다.
    FOLLOWED_UP,
}

class AnswerStanding(
    val state: AnswerState,
    // 뒤에 온 분석과 작업. FOLLOWED_UP이면 적어도 하나는 있다.
    val newerAnalysis: AnalysisId?,
    val laterTask: TaskId?,
)

// 꺼내서 RUNNING으로 바꾼 분석.
class ClaimedAnalysis(
    val analysis: Analysis,
    val repository: TargetRepository,
    val assignment: AgentAssignment,
    val startedAt: Instant,
    // 뜻은 AnalysisJob의 것과 같다.
    val earlier: List<QuestionRecord>,
)

class AnalysisSubmission(
    val analysis: Analysis,
    // false면 진행 중이던 분석이다.
    val created: Boolean,
)

// 그 id의 분석이 없다.
class AnalysisNotFoundException : RuntimeException()

// 이미 끝난 분석은 취소할 수 없다.
class AnalysisNotCancelableException : RuntimeException()

// 답을 기다리는 분석이 아니다. 질문만 낸 분석이 아니거나, 그사이 새 분석이나 작업이 뒤를 이었다.
class AnalysisNotWaitingException : RuntimeException()

// 그 분석에 그 번호의 제안이 없다.
class ProposalNotFoundException : RuntimeException()

// 이미 다르게 정한 제안이다. 새로 정한 것을 조용히 버리지 않으려고 거절한다.
class ProposalAlreadyDecidedException : RuntimeException()

// 화면을 연 뒤에 다른 제안을 정해, 제안을 버리면 달라지는 순서가 사람이 본 것과 다르다.
class DiscardEffectChangedException : RuntimeException()

// 먼저 할 제안을 맡길지 버릴지 아직 정하지 않아, 무엇을 기다릴지 알 수 없다.
class PriorProposalUndecidedException : RuntimeException()

// 답하지 않은 질문이 있어 제안을 맡길 수 없다.
class QuestionsUnansweredException : RuntimeException()

// 댓글로 맡긴 지시나 질문의 답을 붙인 지시가 작업의 지시로 적을 수 있는 길이를 넘는다. excess는 지시에서 줄여야 하는 글자 수다.
class InstructionTooLongException(val excess: Int) : RuntimeException()

// 그 분석에 그 번호의 질문이나 선택지가 없다.
class QuestionNotFoundException : RuntimeException()

// 고른 선택지와 덧붙인 말을 합친 답이 Answer.MAX_LENGTH를 넘는다.
class QuestionAnswerTooLongException : RuntimeException()

// 이미 다르게 답한 질문이다.
class QuestionAlreadyAnsweredException : RuntimeException()

// 같은 이슈의 분석이 이미 진행 중이다. 저장소(AnalysisRepository)가 유일 제약 위반을 이 예외로 바꾼다.
class ActiveAnalysisExistsException : RuntimeException()

// 같은 이슈의 분석을 다른 에이전트가 하고 있다. 새로 고른 에이전트를 조용히 버리지 않으려고 거절한다.
class DifferentAnalysisAgentException : RuntimeException()
