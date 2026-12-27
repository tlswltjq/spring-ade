package com.ade.api

import com.ade.ConditionalOnAppMode
import com.ade.ConditionalOnWorker
import com.ade.application.RunNextVerification
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component

// Presentation 레이어. HTTP 요청 대신 시간이 Business를 호출한다. 프로젝트의 확인을 작업, 분석과 다른 thread에서 하나씩 실행한다. 멈추는 것은 WorkerScheduler가 한다.
@Component
@ConditionalOnAppMode
@ConditionalOnWorker
class VerificationScheduler(
    private val runNextVerification: RunNextVerification,
) {
    private val log: Logger = LoggerFactory.getLogger(javaClass)

    // 하나만 둔다. RUNNING으로 남은 확인을 끊긴 것으로 보기 때문이다(RunNextVerification).
    @Scheduled(initialDelayString = "\${ade.worker.initial-delay:0s}", fixedDelayString = "\${ade.worker.interval:1s}")
    fun verify() {
        try {
            val interrupted: Int = runNextVerification.execute()
            if (interrupted > 0) log.warn("끝을 저장하지 못한 프로젝트의 확인을 끝냈다: {}건", interrupted)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
        } catch (e: Exception) {
            // 꺼낸 확인이 있으면 다음 회차에 INTERRUPTED로 끝낸다.
            log.error("프로젝트의 설정을 확인하는 중 예상하지 못한 오류", e)
        }
    }
}
