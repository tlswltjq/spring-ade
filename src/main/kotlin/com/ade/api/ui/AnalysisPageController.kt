package com.ade.api.ui

import com.ade.api.ErrorCode
import com.ade.application.AcceptProposal
import com.ade.application.AnswerQuestion
import com.ade.application.CancelAnalysis
import com.ade.application.DiscardProposal
import com.ade.application.GetAgents
import com.ade.application.GetAnalysis
import com.ade.application.GetAnalysisBoard
import com.ade.domain.AnalysisFilter
import com.ade.domain.AnalysisId
import com.ade.domain.AnalysisRecord
import com.ade.domain.GitHubSite
import com.ade.domain.Proposal
import com.ade.domain.ProposalNotFoundException
import com.ade.domain.QuestionRecord
import com.ade.domain.Viewer
import jakarta.servlet.http.HttpServletResponse
import java.time.Clock
import org.springframework.http.HttpStatus
import org.springframework.stereotype.Controller
import org.springframework.ui.Model
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.servlet.mvc.support.RedirectAttributes

// 이슈 분석의 화면. 결과를 보고, 질문에 답하고, 제안을 골라 맡긴다. 규칙은 API(AnalysisController)와 같다.
@Controller
class AnalysisPageController(
    private val getAnalysisBoard: GetAnalysisBoard,
    private val getAnalysis: GetAnalysis,
    private val getAgents: GetAgents,
    private val cancelAnalysis: CancelAnalysis,
    private val answerQuestion: AnswerQuestion,
    private val acceptProposal: AcceptProposal,
    private val discardProposal: DiscardProposal,
    private val gitHubSite: GitHubSite,
    private val clock: Clock,
) {
    // page는 1부터 센다.
    @GetMapping("/ui/analyses")
    fun list(@RequestParam(defaultValue = "false") undecided: Boolean, @RequestParam(defaultValue = "1") page: Int, viewer: Viewer?, model: Model): String {
        val filter = AnalysisFilter(undecided, maxOf(page, 1) - 1)
        model.addAttribute("page", AnalysisListPage.of(getAnalysisBoard.execute(viewer, filter), filter, Times(clock)))
        return "ui/analyses"
    }

    // error는 바로 앞에 누른 버튼이 거절된 이유(ErrorCode)다. 아는 코드만 보여 준다.
    @GetMapping("/ui/analyses/{id}")
    fun show(@PathVariable id: String, @RequestParam(required = false) error: String?, viewer: Viewer?, model: Model): String {
        model.addAttribute("live", true)
        return show(id, viewer, ErrorCode.entries.find { it.code == error }?.let { explain(it) }, AnalysisInput(), model)
    }

    @PostMapping("/ui/analyses/{id}/cancel")
    fun cancel(@PathVariable id: String, viewer: Viewer?, redirect: RedirectAttributes): String = change(redirect) { cancelAnalysis.execute(AnalysisId(id), viewer) }

    @PostMapping("/ui/analyses/{id}/proposals/{number}/discard")
    fun discard(@PathVariable id: String, @PathVariable number: Int, viewer: Viewer?, redirect: RedirectAttributes): String =
        change(redirect) { discardProposal.execute(AnalysisId(id), number, viewer) }

    // 답을 고르거나 적은 질문만 저장한다. 하나라도 보낼 수 없는 답이면 아무것도 저장하지 않는다.
    // 그사이 다른 곳에서 다르게 답한 질문이 있으면 거기서 멈추고, 앞의 질문에 한 답은 남는다. 다시 보여 주는 화면에 저장된 대로 나온다.
    @PostMapping("/ui/analyses/{id}/answers")
    fun answer(@PathVariable id: String, @RequestParam fields: Map<String, String>, viewer: Viewer?, response: HttpServletResponse, model: Model): String {
        // 화면을 연 뒤에 다른 곳에서 답한 질문도 본다. 다르게 답했으면 그렇다고 알려야 한다.
        val questions: List<QuestionRecord> = getAnalysis.execute(AnalysisId(id), viewer).record.questions
        val answers: Map<Int, AnswerForm> = AnswerForm.read(questions, fields)
        val problem: String? = if (answers.isEmpty()) "답을 고르거나 적습니다." else questions.firstNotNullOfOrNull { record ->
            answers[record.number]?.problem(record.question)?.let { "Question ${record.number}: $it" }
        }
        if (problem != null) return reject(id, viewer, problem, HttpStatus.BAD_REQUEST, AnalysisInput(answers = answers), response, model)
        return try {
            answers.forEach { (number, form) ->
                if (form.text.isEmpty()) answerQuestion.execute(AnalysisId(id), number, form.option.toInt(), null, viewer) else answerQuestion.execute(AnalysisId(id), number, null, form.text, viewer)
            }
            "redirect:/ui/analyses/{id}"
        } catch (e: RuntimeException) {
            reject(id, viewer, e, AnalysisInput(answers = answers), response, model)
        }
    }

    // 제안을 맡긴다. 범위와 지시는 고친 것만 넘긴다. 고치지 않은 것까지 넘기면 그대로 맡긴 것과 고친 것을 가릴 수 없다.
    @PostMapping("/ui/analyses/{id}/proposals/{number}/accept")
    fun accept(@PathVariable id: String, @PathVariable number: Int, form: ProposalForm, viewer: Viewer?, response: HttpServletResponse, model: Model): String {
        val record: AnalysisRecord = getAnalysis.execute(AnalysisId(id), viewer).record
        val proposal: Proposal = record.proposals.find { it.number == number }?.proposal ?: throw ProposalNotFoundException()
        return try {
            acceptProposal.execute(AnalysisId(id), number, form.editedScope(proposal), form.editedInstruction(proposal), form.agent.ifBlank { null }, after = null, viewer)
            // 고르던 자리로 돌아간다.
            "redirect:/ui/analyses/{id}#proposal-{number}"
        } catch (e: RuntimeException) {
            reject(id, viewer, e, AnalysisInput(proposal = number to form), response, model)
        }
    }

    // 바꾼 뒤 그 분석의 화면으로 돌아간다. 화면을 연 뒤에 상태가 바뀌어 할 수 없게 됐으면 이유를 함께 보여 준다.
    private fun change(redirect: RedirectAttributes, action: () -> Unit): String {
        try {
            action()
        } catch (e: RuntimeException) {
            redirect.addAttribute("error", rejectionOf(e).code)
        }
        return "redirect:/ui/analyses/{id}"
    }

    // 적은 값을 그대로 두고 이유를 보여 준다. 이 화면의 주소는 다시 읽을 수 없으므로 스스로 새로 고치지 않는다.
    private fun reject(id: String, viewer: Viewer?, reason: String, status: HttpStatus, input: AnalysisInput, response: HttpServletResponse, model: Model): String {
        response.status = status.value()
        model.addAttribute("live", false)
        return show(id, viewer, reason, input, model)
    }

    private fun reject(id: String, viewer: Viewer?, e: RuntimeException, input: AnalysisInput, response: HttpServletResponse, model: Model): String =
        rejectionOf(e).let { reject(id, viewer, explain(it), it.status, input, response, model) }

    // 그 분석이나 제안이 없으면 돌아갈 화면이 없으므로 오류 화면을 보여 준다.
    private fun rejectionOf(e: RuntimeException): ErrorCode = ErrorCode.of(e)?.takeIf { it != ErrorCode.ANALYSIS_NOT_FOUND && it != ErrorCode.PROPOSAL_NOT_FOUND } ?: throw e

    private fun show(id: String, viewer: Viewer?, error: String?, input: AnalysisInput, model: Model): String {
        model.addAttribute("analysis", AnalysisDetailPage.of(getAnalysis.execute(AnalysisId(id), viewer), getAgents.execute(), input, gitHubSite, Times(clock)))
        model.addAttribute("error", error)
        return "ui/analysis"
    }

    // API의 설명에는 요청 본문의 이름이 있어 화면의 칸과 맞지 않는다. 그런 것만 화면의 말로 바꾼다.
    private fun explain(errorCode: ErrorCode): String = when (errorCode) {
        ErrorCode.INVALID_TASK_REQUEST -> "Scope는 영문 소문자, 숫자, -로 50자까지, Instructions는 4000자까지 적습니다. 제안에 있던 Scope와 Instructions는 비울 수 없습니다."
        ErrorCode.DIFFERENT_INSTRUCTION -> "Scope가 같은 작업이 다른 지시로 진행 중입니다. 끝난 뒤 맡기거나 Scope를 다르게 고칩니다."
        ErrorCode.DIFFERENT_AGENT -> "Scope가 같은 작업을 다른 에이전트가 맡고 있습니다. 끝난 뒤 맡기거나 Scope를 다르게 고칩니다."
        ErrorCode.DIFFERENT_PRIOR_TASK -> "Scope가 같은 작업이 다른 순서로 진행 중입니다. 끝난 뒤 맡기거나 Scope를 다르게 고칩니다."
        ErrorCode.PRIOR_TASK_REJECTED -> "먼저 할 제안의 작업 뒤에 이을 수 없습니다. Scope가 그 작업과 같거나, 그사이 저장소의 기준 branch 설정이 바뀌었습니다."
        ErrorCode.AGENT_NOT_REGISTERED -> "작업을 맡을 에이전트를 고릅니다."
        ErrorCode.AGENT_NOT_SUITABLE -> "이 일을 맡을 수 없는 에이전트입니다. 코드를 고칠 도구가 없거나 하는 일이 다릅니다. 다른 에이전트를 고릅니다."
        ErrorCode.QUESTIONS_UNANSWERED -> "답하지 않은 질문이 있습니다. 모두 답한 뒤 맡깁니다."
        ErrorCode.QUESTION_ALREADY_ANSWERED -> "이미 다르게 답한 질문이 있습니다. 답을 바꾸려면 제안의 Instructions를 고쳐서 맡깁니다."
        ErrorCode.PRIOR_PROPOSAL_UNDECIDED -> "먼저 할 제안을 아직 정하지 않았습니다. 그 제안부터 맡기거나 버립니다."
        ErrorCode.INSTRUCTION_TOO_LONG -> "질문과 답을 붙이면 Instructions가 4000자를 넘습니다. 줄여서 다시 맡깁니다."
        else -> errorCode.detail
    }
}
