package com.ade.application

import com.ade.domain.Inquiry
import com.ade.domain.InquiryDesk
import com.ade.domain.InquiryId
import com.ade.domain.RecordAccess
import com.ade.domain.Viewer
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional

// 기능: 질문 하나의 조회. 이미 답했거나 거둔 것도 읽는다.
@Service
class GetInquiry(
    private val recordAccess: RecordAccess,
    private val inquiryDesk: InquiryDesk,
) {
    @Transactional(readOnly = true)
    fun execute(id: InquiryId, viewer: Viewer? = null): Inquiry {
        recordAccess.requireVisible(viewer, id)
        return inquiryDesk.read(id)
    }
}
