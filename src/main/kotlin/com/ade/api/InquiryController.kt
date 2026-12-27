package com.ade.api

import com.ade.application.AnswerInquiry
import com.ade.application.GetInquiry
import com.ade.application.GetOpenInquiries
import com.ade.domain.Inquiry
import com.ade.domain.InquiryAnswer
import com.ade.domain.InquiryChoice
import com.ade.domain.InquiryId
import com.ade.domain.Viewer
import java.time.Instant
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RestController

// 일을 하다가 사람에게 물은 것을 읽고 답하는 API.
@RestController
class InquiryController(
    private val getOpenInquiries: GetOpenInquiries,
    private val getInquiry: GetInquiry,
    private val answerInquiry: AnswerInquiry,
) {
    // 답을 기다리는 것만, 오래 기다린 것부터다.
    @GetMapping("/inquiries")
    fun list(viewer: Viewer?): List<InquiryResponse> = getOpenInquiries.execute(viewer).map { InquiryResponse.from(it) }

    @GetMapping("/inquiries/{id}")
    fun get(@PathVariable id: Long, viewer: Viewer?): InquiryResponse = InquiryResponse.from(getInquiry.execute(InquiryId(id), viewer))

    // 처음 온 답 하나만 받는다. 같은 답을 다시 보내면 그대로 200이고, 이미 다르게 답했거나 답이 필요 없어졌으면 409다.
    @PostMapping("/inquiries/{id}/answer")
    fun answer(@PathVariable id: Long, @RequestBody request: InquiryAnswerRequest, viewer: Viewer?): InquiryResponse =
        InquiryResponse.from(answerInquiry.execute(InquiryId(id), toChoice(request.option, request.text), viewer))

    companion object {
        // 화면도 쓴다. 둘 다 적었거나 하나도 적지 않았으면 어느 쪽인지 짐작하지 않는다.
        fun toChoice(option: Int?, text: String?): InquiryChoice = when {
            option != null && text == null -> InquiryChoice.Option(option)
            option == null && text != null && text.isNotBlank() && text.trim().length <= InquiryAnswer.MAX_LENGTH -> InquiryChoice.Text(text.trim())
            else -> throw InvalidInquiryAnswerException()
        }
    }
}

// 둘 가운데 하나만 적는다.
class InquiryAnswerRequest(
    // 고른 선택지의 번호. 1부터 센다.
    val option: Int? = null,
    val text: String? = null,
)

class InquiryResponse(
    val id: Long,
    // 예: Q12. 댓글로 답할 때 적는다.
    val label: String,
    // 무엇이 물었는지. TASK면 작업의 id, GOAL이면 지시의 id다.
    val subjectKind: String,
    val subjectId: String,
    val repo: String,
    // 질문을 단 이슈나 PR의 번호.
    val issue: Int?,
    val question: String,
    val background: String?,
    val options: List<String>,
    // 추천하는 선택지의 번호. 1부터 센다.
    val recommended: Int?,
    val reason: String?,
    // OPEN, ANSWERED, WITHDRAWN 가운데 하나다.
    val status: String,
    val answer: String?,
    val answeredOption: Int?,
    // 로그인이 없는 서버의 화면이나 API로 답했으면 null이다.
    val answeredBy: String?,
    val askedAt: Instant,
    val answeredAt: Instant?,
) {
    companion object {
        fun from(inquiry: Inquiry) = with(inquiry) {
            InquiryResponse(
                id.value, id.label, subject.kind.name, subject.id, repository.name, issueNumber,
                content.question, content.background, content.options, content.recommended, content.reason,
                status.name, answer?.text, answer?.option, answer?.by, askedAt, answer?.answeredAt,
            )
        }
    }
}

class InvalidInquiryAnswerException : RuntimeException()
