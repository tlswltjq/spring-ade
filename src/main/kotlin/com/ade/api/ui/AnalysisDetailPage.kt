package com.ade.api.ui

import com.ade.domain.AgentWork
import com.ade.domain.AnalysisDetail
import com.ade.domain.AnalysisRecord
import com.ade.domain.AnalysisStatus
import com.ade.domain.Answer
import com.ade.domain.AnswerStanding
import com.ade.domain.AnswerState
import com.ade.domain.AnswerText
import com.ade.domain.DiscardEffect
import com.ade.domain.GitHubSite
import com.ade.domain.Proposal
import com.ade.domain.ProposalDecisionType
import com.ade.domain.ProposalRecord
import com.ade.domain.QuestionRecord
import com.ade.domain.RegisteredAgent
import com.ade.domain.TaskOrder

// 분석 상세 화면에 보여 줄 것. 화면은 여기의 글을 그대로 쓴다.
class AnalysisDetailPage(
    val id: String,
    val repo: String,
    val issue: Int,
    val issueHref: String,
    val badge: Badge,
    // 취소를 받아 멈추는 중이다.
    val canceling: Boolean,
    val cancelable: Boolean,
    val failureReason: String?,
    // 기다리는 분석일 때만 있다.
    val waits: List<String>,
    // 지금 실행하고 있다.
    val running: Boolean,
    // 제안을 냈거나, 낼 것이 없다고 보고 끝냈다.
    val finished: Boolean,
    val summary: String?,
    val questions: List<QuestionDetail>,
    // 답을 적을 칸을 보여 준다. 맡길 제안이 남지 않았고 이어서 분석할 것도 아니면 답을 쓸 곳이 없다.
    val answerable: Boolean,
    // 제안 없이 질문만 낸 분석에만 있다.
    val answering: Answering?,
    // 거절되어 다시 보여 주는 답이 있다.
    val unsentAnswers: Boolean,
    val proposals: List<ProposalDetail>,
    // 맡길지 버릴지 정할 것이 남았다.
    val undecided: Boolean,
    // 같은 이슈에 따로 맡긴 끝나지 않은 일. 막지 않고 알리기만 한다.
    val others: List<OverlapRow>,
    // 예: analyst 2번 버전, claude-opus-5-6
    val agent: String,
    // 예: anthropic-key. 고른 이유
    val resource: String?,
    val commit: String?,
    val commitHref: String?,
    // 예: 모델 12번, 도구 30번
    val calls: String?,
    val usage: UsageTotal?,
    val charged: String?,
    val submitted: Moment,
    val took: String?,
) {
    companion object {
        // changeable이 아니면 프로젝트로 옮기지 않은 옛 기록이라 볼 수만 있다. input은 바로 앞에 보냈지만 거절된 것이다.
        fun of(detail: AnalysisDetail, changeable: Boolean, agents: List<RegisteredAgent>, input: AnalysisInput, site: GitHubSite, times: Times): AnalysisDetailPage = with(detail.record) {
            val undecided: Int = proposals.count { it.decision == null }
            val taskAgents: List<String> = agents.map { it.profile }.filter { it.takes(AgentWork.TASK) }.map { it.name }
            AnalysisDetailPage(
                id = analysis.id.value,
                repo = analysis.repo,
                issue = analysis.issueNumber,
                issueHref = site.issue(analysis.repo, analysis.issueNumber),
                badge = Badge.of(analysis.status, proposals.size, undecided, detail.answer?.state),
                canceling = analysis.cancelRequested,
                cancelable = analysis.status == AnalysisStatus.QUEUED || (analysis.status == AnalysisStatus.RUNNING && !analysis.cancelRequested),
                failureReason = failureReason,
                waits = if (analysis.status == AnalysisStatus.QUEUED) waitsOf(detail.wait, times) else emptyList(),
                running = analysis.status == AnalysisStatus.RUNNING,
                finished = analysis.status == AnalysisStatus.SUCCEEDED,
                summary = summary,
                questions = questions.map { QuestionDetail.of(it, input.answers[it.number], times) },
                answerable = unanswered && (undecided > 0 || (changeable && detail.answer.isOpen)),
                answering = detail.answer?.let { Answering.of(it, unanswered, changeable) },
                // 이어서 분석하지 못했어도 답은 저장했으면 보낼 것이 남지 않았다.
                unsentAnswers = input.answers.isNotEmpty() && unanswered,
                proposals = proposals.map { ProposalDetail.of(it, this, taskAgents, detail.defaultAgent, input, site, times) },
                undecided = undecided > 0,
                others = detail.others.map { OverlapRow.of(it, analysis.repo, site) },
                agent = listOfNotNull("${analysis.agentName}${agentVersion?.let { " v$it" }.orEmpty()}", model).joinToString(),
                resource = resourceName?.let { name -> listOfNotNull(name, resourceReason).joinToString(". ") },
                commit = commit?.take(7),
                commitHref = commit?.let { site.commit(analysis.repo, it) },
                calls = modelCalls?.let { "Model $it, tools ${toolCalls ?: 0}" },
                usage = usage?.let { UsageTotal.of(it.models, running = false, complete = it.complete) },
                charged = chargedUsd?.let { usd(it) },
                submitted = times.moment(analysis.createdAt),
                took = startedAt?.let { times.took(it, finishedAt) },
            )
        }
    }
}

private val AnswerStanding?.isOpen: Boolean get() = this != null && state != AnswerState.FOLLOWED_UP

// 제안 없이 질문만 낸 분석에 답하고 이어서 분석하는 것.
class Answering(
    val guide: String,
    // 답을 저장하고 이어서 분석하는 버튼의 이름. 이미 이어졌으면 없다.
    val button: String?,
    // 답하지 않기로 할 수 있다.
    val dismissible: Boolean,
    // 이미 이어진 분석이나 작업.
    val next: StepLink?,
) {
    companion object {
        fun of(standing: AnswerStanding, unanswered: Boolean, changeable: Boolean) = Answering(
            guide = when {
                standing.newerAnalysis != null -> "이 뒤에 같은 이슈를 새로 분석해 여기에는 답하지 않아도 됩니다."
                standing.laterTask != null -> "이 뒤에 같은 이슈를 작업으로 맡겨 여기에는 답하지 않아도 됩니다."
                !changeable -> "프로젝트로 옮기지 않은 옛 기록이라 볼 수만 있습니다."
                else -> listOfNotNull(
                    "답하지 않기로 한 분석입니다. 마음이 바뀌면 아래에서 이어서 합니다.".takeIf { standing.state == AnswerState.DISMISSED },
                    if (unanswered) "답에 따라 할 일이 달라져 제안을 내지 않았습니다. 모두 답하면 그 답을 넘겨 새로 분석합니다. 한번 저장한 답은 바꿀 수 없습니다. 이슈에 답을 쓰고 /ade 분석이라고 댓글을 달아도 됩니다."
                    else "답은 모두 저장했습니다. 그 답을 넘겨 새로 분석해야 제안이 나옵니다.",
                ).joinToString(" ")
            },
            button = if (changeable && standing.isOpen) (if (unanswered) "답하고 분석" else "다시 분석") else null,
            dismissible = changeable && standing.state == AnswerState.WAITING,
            next = standing.newerAnalysis?.let { StepLink("분석 보기", "/ui/analyses/${it.value}") } ?: standing.laterTask?.let { StepLink("작업 보기", "/ui/tasks/${it.value}") },
        )
    }
}

class QuestionDetail(
    val number: Int,
    val text: String,
    // 추천하는 이유.
    val reason: String,
    val options: List<InquiryOption>,
    // 선택지에 없는 답을 고르는 것.
    val other: Choice,
    // 거절되기 전에 적은 조건이나 답.
    val typed: String,
    // 저장한 답.
    val answer: String?,
    val answered: Moment?,
    // 다르게 저장된 답이 있어 받지 않은 답.
    val refused: String?,
) {
    val maxLength: Int get() = Answer.MAX_LENGTH

    // 고른 선택지와 적은 글 사이에 붙는 말. 미리보기가 쓴다.
    val added: String get() = AnswerText.ADDED

    companion object {
        fun of(record: QuestionRecord, form: AnswerForm?, times: Times) = with(record.question) {
            QuestionDetail(
                number = record.number,
                text = text,
                reason = reason,
                options = options.mapIndexed { index, option ->
                    InquiryOption(index + 1, option, if (index + 1 == recommended) "$option (recommended)" else option, form?.option == "${index + 1}")
                },
                other = Choice(AnswerForm.OTHER, "Other", form?.option == AnswerForm.OTHER),
                typed = form?.text.orEmpty(),
                answer = record.answer?.text,
                answered = record.answer?.let { times.moment(it.answeredAt) },
                refused = record.answer?.let { saved -> form?.answer(this)?.takeIf { it != saved.text } },
            )
        }
    }
}

class ProposalDetail(
    val number: Int,
    // 없으면 이슈 전체다.
    val scope: String?,
    val instruction: String,
    val reason: String,
    val files: List<EvidenceFile>,
    // 예: 제안 1의 PR이 병합된 뒤에 시작합니다. 먼저 할 제안을 버려 기다릴 것이 없어졌으면 그렇다고 한다. 맡긴 뒤에는 없다. API로 다른 작업을 기다리게 했을 수 있고, 무엇을 기다리는지는 작업의 화면에 있다.
    val order: String?,
    // 어떻게 정했는지. 아직 정하지 않았으면 없다.
    val decision: Badge?,
    val decided: Moment?,
    val taskId: String?,
    // 정하지 않았지만 지금은 맡길 수 없는 이유. 버릴 수는 있다.
    val blocked: String?,
    val agents: List<Choice>,
    val form: ProposalForm,
    // 고치던 것이 있어 처음부터 펼쳐 둔다.
    val editing: Boolean,
    // 칸에 채워 둔 것이 제안과 다르다.
    val edited: Boolean,
    // 거절됐는데 이제는 맡길 수 없어 칸에 다시 채워 줄 수 없는 것.
    val unsent: ProposalForm?,
    // 지시를 적는 칸의 길이. 맡길 수 없으면 없다.
    val room: InstructionRoom?,
    // 버리면 뒤의 제안이 기다리는 것이 바뀐다. 바뀌는 것이 없으면 묻지 않고 버린다.
    val discard: DiscardDetail?,
) {
    companion object {
        fun of(record: ProposalRecord, analysis: AnalysisRecord, agents: List<String>, defaultAgent: String?, input: AnalysisInput, site: GitHubSite, times: Times): ProposalDetail = with(record.proposal) {
            val form: ProposalForm? = input.proposal?.takeIf { (number, _) -> number == record.number }?.second
            val prior: ProposalRecord? = analysis.findPrior(record)
            val chosen: String = form?.agent ?: defaultAgent.orEmpty()
            val blocked: String? = when {
                record.decision != null -> null
                analysis.unanswered -> "위의 질문에 모두 답하면 맡길 수 있습니다."
                prior != null && prior.decision == null -> "Proposal ${prior.number}부터 맡기거나 버려야 맡길 수 있습니다."
                agents.isEmpty() -> "작업을 맡을 에이전트가 없습니다. Agents에서 먼저 등록합니다."
                else -> null
            }
            ProposalDetail(
                number = record.number,
                scope = scope,
                instruction = instruction,
                reason = reason,
                files = evidenceFiles.map { EvidenceFile.of(it, analysis, site) },
                order = when {
                    record.decision != null || after == null -> null
                    prior == null -> "먼저 할 제안을 제외해 기다리지 않습니다. 맡기면 바로 시작합니다."
                    else -> "Proposal ${prior.number}의 PR이 병합된 뒤에 시작합니다."
                },
                decision = when (record.decision?.type) {
                    ProposalDecisionType.ACCEPTED -> Badge("Accepted", "good")
                    ProposalDecisionType.EDITED -> Badge("Accepted with edits", "good")
                    ProposalDecisionType.DISCARDED -> Badge("Discarded", "plain")
                    null -> null
                },
                decided = record.decision?.let { times.moment(it.decidedAt) },
                taskId = record.decision?.taskId?.value,
                blocked = blocked,
                agents = (if (chosen in agents) emptyList() else listOf(Choice("", "Select", true))) +
                    agents.map { Choice(it, if (it == defaultAgent) "$it (default)" else it, it == chosen) },
                form = form ?: ProposalForm.of(this, chosen),
                editing = form != null,
                edited = form?.isEdited(this) == true,
                unsent = form?.takeIf { it.isEdited(this) && (record.decision != null || blocked != null) },
                room = if (record.decision != null || blocked != null) null else InstructionRoom.of(this, analysis, form),
                discard = if (record.decision != null) null else DiscardDetail.of(record, analysis, isOpen = input.discarding == record.number),
            )
        }
    }
}

// 지시를 적는 칸에 적을 수 있는 길이. 질문과 답이 뒤에 붙고, 합친 것이 상한을 넘을 수 없다.
class InstructionRoom(
    // 뒤에 붙는 질문과 답. 질문이 없었으면 없다.
    val answers: String?,
    // 칸의 지시가 제안과 다른지. 고치면 answers의 첫 줄이 달라진다.
    val isEdited: Boolean,
    // 사람이 적을 수 있는 글자 수.
    val left: Int,
    // 칸의 지시가 이미 넘쳐, 맡기려면 줄여야 하는 글자 수. 넘치지 않으면 0이다.
    val excess: Int,
    // 아래 셋은 form.js가 적는 동안 센다. 붙는 글의 길이는 고쳤는지에 따라 다르다.
    val limit: Int,
    val answersLength: Int,
    val editedAnswersLength: Int,
) {
    companion object {
        fun of(proposal: Proposal, analysis: AnalysisRecord, form: ProposalForm?): InstructionRoom {
            val limit: Int = TaskOrder.MAX_INSTRUCTION_LENGTH
            val isEdited: Boolean = form != null && fromTextarea(form.instruction) != fromTextarea(proposal.instruction)
            val editedLength: Int = analysis.answersAfter(isEdited = true).length
            return InstructionRoom(
                answers = analysis.answersAfter(isEdited).trim().ifEmpty { null },
                isEdited = isEdited,
                left = maxOf(limit - editedLength, 0),
                excess = analysis.excessOf(proposal, edited = if (isEdited) fromTextarea(form.instruction).orEmpty() else null),
                limit = limit,
                answersLength = analysis.answersAfter(isEdited = false).length,
                editedAnswersLength = editedLength,
            )
        }
    }
}

// 버리기 전에 보여 주는, 뒤의 제안이 기다리는 것의 변화.
class DiscardDetail(
    // 제안마다 한 줄이다.
    val lines: List<String>,
    // 보여 준 것을 숨은 칸(DiscardForm)에 넣어 함께 보낸다.
    val followers: String,
    val next: Int?,
    // 달라진 것을 다시 확인하게 처음부터 펼쳐 둔다.
    val isOpen: Boolean,
) {
    companion object {
        fun of(proposal: ProposalRecord, analysis: AnalysisRecord, isOpen: Boolean): DiscardDetail? {
            val effect: DiscardEffect = analysis.findDiscardEffect(proposal)
            if (effect == DiscardEffect.NONE) return null
            val then: String = when {
                effect.next == null -> "기다릴 것이 없어져, 맡기면 바로 시작합니다."
                // 먼저 할 제안을 맡긴 뒤라 그 작업이 이미 끝났을 수 있다. 어떻게 끝났는지에 따라 다르다.
                analysis.proposals.single { it.number == effect.next }.decision != null -> "이미 맡긴 Proposal ${effect.next}의 PR이 병합되기를 기다립니다. 벌써 병합됐으면 맡기는 대로 시작하고, 그 작업이 실패했거나 취소됐거나 PR이 닫혔으면 시작하지 않습니다."
                else -> "Proposal ${effect.next}의 PR을 기다립니다."
            }
            return DiscardDetail(effect.followers.map { "Proposal $it${if (it % 10 in TOPIC_WITHOUT_FINAL) "는" else "은"} $then" }, effect.followers.joinToString(","), effect.next, isOpen)
        }

        // 이, 사, 오, 구. 받침이 없다.
        private val TOPIC_WITHOUT_FINAL: Set<Int> = setOf(2, 4, 5, 9)
    }
}

// 근거로 읽은 파일. 분석이 읽은 commit의 것을 연다.
class EvidenceFile(
    val path: String,
    val href: String?,
) {
    companion object {
        fun of(path: String, analysis: AnalysisRecord, site: GitHubSite) = EvidenceFile(
            path = path,
            href = analysis.commit?.let { site.file(analysis.analysis.repo, it, path) },
        )
    }
}
