package com.ade.api

import com.ade.ConditionalOnWorker
import com.ade.application.RunNextTask
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import org.springframework.context.annotation.Configuration
import org.springframework.scheduling.annotation.EnableScheduling
import org.springframework.scheduling.annotation.Scheduled

// Presentation 레이어. HTTP 요청 대신 시간이 Business를 호출한다.
// 기다리는 작업을 하나씩 꺼내 실행하고, 없으면 ade.worker.interval만큼 쉰다.
// scheduler thread가 하나라 이 서버에서 동시에 실행하는 작업은 하나다.
@Configuration(proxyBeanMethods = false)
@EnableScheduling
@ConditionalOnWorker
class WorkerScheduler(
    private val runNextTask: RunNextTask,
) {
    private val log: Logger = LoggerFactory.getLogger(javaClass)

    // initial-delay는 테스트가 첫 회차를 미룰 때 쓴다.
    @Scheduled(initialDelayString = "\${ade.worker.initial-delay:0s}", fixedDelayString = "\${ade.worker.interval:1s}")
    fun run() {
        try {
            while (runNextTask.execute()) {
                // 서버가 멈추는 중이면 다음 작업을 꺼내지 않는다.
                if (Thread.currentThread().isInterrupted) return
            }
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
        } catch (e: Exception) {
            // 다음 회차에 다시 꺼낸다.
            log.error("작업을 실행하는 중 예상하지 못한 오류", e)
        }
    }
}
