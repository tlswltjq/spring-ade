package com.ade.api

import com.ade.ConditionalOnAppMode
import com.ade.ConditionalOnWorker
import com.ade.application.AdvanceGoals
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component

// Presentation 레이어. HTTP 요청 대신 시간이 Business를 호출한다. 멈추는 것은 WorkerScheduler가 한다.
@Component
@ConditionalOnAppMode
@ConditionalOnWorker
class GoalScheduler(
    private val advanceGoals: AdvanceGoals,
) {
    private val log: Logger = LoggerFactory.getLogger(javaClass)

    // 하나만 둔다. 둘이 함께 돌면 같은 이슈를 두 번 만들 수 있다.
    @Scheduled(initialDelayString = "\${ade.worker.initial-delay:0s}", fixedDelayString = "\${ade.worker.pull-request-interval:1m}")
    fun advance() {
        try {
            advanceGoals.execute()
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
        } catch (e: Exception) {
            log.error("지시를 이어서 하는 중 예상하지 못한 오류", e)
        }
    }
}
