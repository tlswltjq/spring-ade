package com.ade.application

import com.ade.domain.Inquiry
import com.ade.domain.InquiryDesk
import com.ade.domain.RecordAccess
import com.ade.domain.Viewer
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional

// 기능: 사람의 답을 기다리는 질문의 조회. 오래 기다린 것부터다.
@Service
class GetOpenInquiries(
    private val recordAccess: RecordAccess,
    private val inquiryDesk: InquiryDesk,
) {
    @Transactional(readOnly = true)
    fun execute(viewer: Viewer?): List<Inquiry> = inquiryDesk.findOpen(recordAccess.scopeOf(viewer))
}
