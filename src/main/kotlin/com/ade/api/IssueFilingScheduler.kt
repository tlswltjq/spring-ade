package com.ade.api

import com.ade.ConditionalOnAppMode
import com.ade.ConditionalOnWorker
import com.ade.application.FileIssues
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component

// Presentation 레이어. HTTP 요청 대신 시간이 Business를 호출한다. 멈추는 것은 WorkerScheduler가 한다.
@Component
@ConditionalOnAppMode
@ConditionalOnWorker
class IssueFilingScheduler(
    private val fileIssues: FileIssues,
) {
    private val log: Logger = LoggerFactory.getLogger(javaClass)

    @Scheduled(initialDelayString = "\${ade.worker.initial-delay:0s}", fixedDelayString = "\${ade.worker.pull-request-interval:1m}")
    fun file() {
        try {
            fileIssues.execute()
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
        } catch (e: Exception) {
            log.error("이슈를 등록하는 중 예상하지 못한 오류", e)
        }
    }
}
