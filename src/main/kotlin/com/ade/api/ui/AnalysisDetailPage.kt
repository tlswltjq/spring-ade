package com.ade.api.ui

import com.ade.domain.AgentWork
import com.ade.domain.AnalysisDetail
import com.ade.domain.AnalysisRecord
import com.ade.domain.AnalysisStatus
import com.ade.domain.AnswerStanding
import com.ade.domain.AnswerState
import com.ade.domain.GitHubSite
import com.ade.domain.ProposalDecisionType
import com.ade.domain.ProposalRecord
import com.ade.domain.QuestionRecord
import com.ade.domain.RegisteredAgent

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
            val taskAgents: List<String> = agents.map { it.profile }.filter { it.executor.work == AgentWork.TASK }.map { it.name }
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
                proposals = proposals.map { ProposalDetail.of(it, this, taskAgents, detail.defaultAgent, input.proposal?.takeIf { (number, _) -> number == it.number }?.second, site, times) },
                undecided = undecided > 0,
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
    val options: List<Choice>,
    // 선택지에 없는 답을 고르는 것.
    val other: Choice,
    // 거절되기 전에 적은 답.
    val typed: String,
    // 저장한 답.
    val answer: String?,
    val answered: Moment?,
    // 다르게 저장된 답이 있어 받지 않은 답.
    val refused: String?,
) {
    companion object {
        fun of(record: QuestionRecord, form: AnswerForm?, times: Times) = with(record.question) {
            QuestionDetail(
                number = record.number,
                text = text,
                reason = reason,
                options = options.mapIndexed { index, option ->
                    val value: String = (index + 1).toString()
                    Choice(value, if (index + 1 == recommended) "$option (recommended)" else option, form?.option == value)
                },
                other = Choice(AnswerForm.OTHER, "Other", form?.option == AnswerForm.OTHER),
                typed = form?.text.orEmpty(),
                answer = record.answer?.text,
                answered = record.answer?.let { times.moment(it.answeredAt) },
                refused = record.answer?.let { saved -> form?.let { it.text.ifEmpty { options.getOrNull((it.option.toIntOrNull() ?: 0) - 1) } }?.takeIf { it != saved.text } },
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
    // 예: 제안 1의 PR이 병합된 뒤에 시작합니다. 맡긴 뒤에는 없다. API로 다른 작업을 기다리게 했을 수 있고, 무엇을 기다리는지는 작업의 화면에 있다.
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
) {
    companion object {
        fun of(record: ProposalRecord, analysis: AnalysisRecord, agents: List<String>, defaultAgent: String?, form: ProposalForm?, site: GitHubSite, times: Times): ProposalDetail = with(record.proposal) {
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
                order = prior?.takeIf { record.decision == null }?.let { "Proposal ${it.number}의 PR이 병합된 뒤에 시작합니다." },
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
            )
        }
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
