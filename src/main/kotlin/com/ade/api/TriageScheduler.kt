package com.ade.api

import com.ade.ConditionalOnAppMode
import com.ade.ConditionalOnWorker
import com.ade.application.CollectNewIssues
import com.ade.application.TriageNextIssue
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component

// Presentation 레이어. HTTP 요청 대신 시간이 Business를 호출한다. 멈추는 것은 WorkerScheduler가 한다.
// 접수와 분류를 다른 thread에서 실행한다. 작업이 모두 돌고 있거나 분류가 오래 걸려도 새 이슈를 접수한다.
@Component
@ConditionalOnAppMode
@ConditionalOnWorker
class TriageScheduler(
    private val collectNewIssues: CollectNewIssues,
    private val triageNextIssue: TriageNextIssue,
) {
    private val log: Logger = LoggerFactory.getLogger(javaClass)

    @Scheduled(initialDelayString = "\${ade.worker.initial-delay:0s}", fixedDelayString = "\${ade.worker.pull-request-interval:1m}")
    fun collect() {
        try {
            collectNewIssues.execute()
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
        } catch (e: Exception) {
            log.error("새 이슈를 접수하는 중 예상하지 못한 오류", e)
        }
    }

    // 하나만 둔다. 둘이 함께 돌면 서로 분류하던 것을 끊긴 것으로 본다(TriageFinisher.releaseInterrupted).
    @Scheduled(initialDelayString = "\${ade.worker.initial-delay:0s}", fixedDelayString = "\${ade.worker.interval:1s}")
    fun triage() {
        try {
            triageNextIssue.execute()
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
        } catch (e: Exception) {
            // 꺼낸 이슈가 있으면 다음 회차에 다시 기다리게 한다.
            log.error("이슈를 분류하는 중 예상하지 못한 오류", e)
        }
    }
}
