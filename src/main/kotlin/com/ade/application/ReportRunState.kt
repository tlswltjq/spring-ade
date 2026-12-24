package com.ade.application

import com.ade.domain.RunStateReporter
import org.springframework.stereotype.Service

// 기능: 대기열과 자원의 지금 상태를 지표로 내보낸다.
@Service
class ReportRunState(
    private val runStateReporter: RunStateReporter,
) {
    fun execute() = runStateReporter.report()
}
