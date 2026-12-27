package com.ade.application

import com.ade.domain.Inquiry
import com.ade.domain.InquiryChoice
import com.ade.domain.InquiryDesk
import com.ade.domain.InquiryId
import com.ade.domain.RecordAccess
import com.ade.domain.Viewer
import org.springframework.stereotype.Service

// 기능: 질문에 답한다. 물은 작업은 다시 차례를 기다려 이어서 한다.
@Service
class AnswerInquiry(
    private val recordAccess: RecordAccess,
    private val inquiryDesk: InquiryDesk,
) {
    fun execute(id: InquiryId, choice: InquiryChoice, viewer: Viewer? = null): Inquiry {
        recordAccess.requireChangeable(viewer, id)
        return inquiryDesk.answer(id, choice, viewer?.login)
    }
}
