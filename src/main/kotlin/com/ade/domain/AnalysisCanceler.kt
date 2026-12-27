package com.ade.domain

import com.ade.storage.AnalysisRepository
import java.time.Clock
import java.time.Instant
import org.springframework.stereotype.Component
import org.springframework.transaction.annotation.Transactional

// 분석을 취소한다. 기다리는 분석은 바로 CANCELED가 되고, 실행 중인 분석은 취소를 받아 둔다.
// 실행 중인 분석은 모델을 부르거나 도구를 실행하기 전에 취소를 보고 멈춘다(IssueAnalyzer). 이미 보낸 요청은 답을 기다린다. 끊으면 쓴 token을 알 수 없다.
@Component
class AnalysisCanceler(
    private val analysisReader: AnalysisReader,
    private val analysisRepository: AnalysisRepository,
    private val issueReporter: IssueReporter,
    private val clock: Clock,
) {
    @Transactional
    fun cancel(id: AnalysisId) {
        analysisReader.read(id)
        // 상태는 QUEUED, RUNNING, 끝의 차례로만 바뀐다. 이 차례로 보면 그사이 worker가 꺼내도 놓치지 않는다.
        if (analysisRepository.cancelQueued(id, Instant.now(clock))) return issueReporter.ended(id)
        if (!cancelRunning(id)) throw AnalysisNotCancelableException()
    }

    // 실행 중인 분석의 취소를 받는다. 실행 중이 아니면 false다.
    @Transactional
    fun cancelRunning(id: AnalysisId): Boolean {
        val requested: Boolean = analysisRepository.lockRunning(id) ?: return false
        if (!requested) analysisRepository.requestCancel(id)
        return true
    }
}
