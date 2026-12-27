package com.ade.api.ui

import com.ade.api.ErrorCode
import com.ade.api.InquiryController
import com.ade.application.AnswerInquiry
import com.ade.application.GetInquiry
import com.ade.domain.GitHubSite
import com.ade.domain.InquiryChoice
import com.ade.domain.InquiryId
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

// 질문에 답하는 화면. 답하는 칸은 다른 화면에도 있고(ui/inquiry의 조각), 모두 여기로 보낸다.
@Controller
class InquiryPageController(
    private val getInquiry: GetInquiry,
    private val answerInquiry: AnswerInquiry,
    private val gitHubSite: GitHubSite,
    private val clock: Clock,
) {
    @GetMapping("/ui/inquiries/{id}")
    fun show(@PathVariable id: Long, viewer: Viewer?, model: Model): String = show(id, screenOf(id), InquiryForm(), error = null, viewer, model)

    // 답하면 칸이 있던 화면(back)으로 돌아간다. 받지 못한 답은 적은 그대로 두고 이유를 보여 준다.
    @PostMapping("/ui/inquiries/{id}/answer")
    fun answer(@PathVariable id: Long, form: InquiryForm, @RequestParam(required = false) back: String?, viewer: Viewer?, response: HttpServletResponse, model: Model): String {
        val target: String = back?.takeIf { SCREEN.matches(it) } ?: screenOf(id)
        if (form.problem != null) return reject(id, target, form, form.problem, HttpStatus.BAD_REQUEST, viewer, response, model)
        return try {
            answerInquiry.execute(InquiryId(id), choiceOf(form), viewer)
            "redirect:$target"
        } catch (e: RuntimeException) {
            val errorCode: ErrorCode = ErrorCode.of(e)?.takeIf { it != ErrorCode.INQUIRY_NOT_FOUND } ?: throw e
            reject(id, target, form, errorCode.detail, errorCode.status, viewer, response, model)
        }
    }

    private fun choiceOf(form: InquiryForm): InquiryChoice =
        if (form.text.isBlank()) InquiryController.toChoice(form.option.toInt(), null) else InquiryController.toChoice(null, fromTextarea(form.text))

    // 이 화면의 주소는 다시 읽을 수 없으므로 스스로 새로 고치지 않는다.
    private fun reject(id: Long, back: String, form: InquiryForm, reason: String, status: HttpStatus, viewer: Viewer?, response: HttpServletResponse, model: Model): String {
        response.status = status.value()
        model.addAttribute("live", false)
        return show(id, back, form, reason, viewer, model)
    }

    private fun show(id: Long, back: String, form: InquiryForm, error: String?, viewer: Viewer?, model: Model): String {
        model.addAttribute("inquiry", InquiryCard.of(getInquiry.execute(InquiryId(id), viewer), back, gitHubSite, Times(clock), form))
        model.addAttribute("error", error)
        return "ui/inquiry-page"
    }

    private fun screenOf(id: Long): String = "/ui/inquiries/$id"

    companion object {
        // 다른 사이트로 보내거나 redirect의 문법({})을 넣지 못하게, ADE의 화면 주소에 쓰는 글자만 받는다.
        private val SCREEN = Regex("/ui/[A-Za-z0-9/_.-]*(\\?[A-Za-z0-9=&_.-]*)?(#[A-Za-z0-9_-]*)?")
    }
}
