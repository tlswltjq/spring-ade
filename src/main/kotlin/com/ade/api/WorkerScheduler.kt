package com.ade.api

import com.ade.ConditionalOnWorker
import com.ade.application.OpenPendingPullRequests
import com.ade.application.RecoverAbandonedTasks
import com.ade.application.RunNextTask
import com.ade.domain.Recovery
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import org.springframework.context.annotation.Configuration
import org.springframework.scheduling.annotation.EnableScheduling
import org.springframework.scheduling.annotation.Scheduled

// Presentation 레이어. HTTP 요청 대신 시간이 Business를 호출한다.
// 기다리는 작업을 하나씩 꺼내 실행하고, 그때마다 ade.worker.interval만큼 쉰다.
// scheduler thread가 하나라 이 서버에서 동시에 실행하는 작업은 하나다. 남은 PR을 여는 일도 작업과 작업 사이에만 한다.
@Configuration(proxyBeanMethods = false)
@EnableScheduling
@ConditionalOnWorker
class WorkerScheduler(
    private val runNextTask: RunNextTask,
    private val openPendingPullRequests: OpenPendingPullRequests,
    private val recoverAbandonedTasks: RecoverAbandonedTasks,
) {
    private val log: Logger = LoggerFactory.getLogger(javaClass)

    // initial-delay는 테스트가 첫 회차를 미룰 때 쓴다.
    @Scheduled(initialDelayString = "\${ade.worker.initial-delay:0s}", fixedDelayString = "\${ade.worker.interval:1s}")
    fun run() {
        try {
            runNextTask.execute()
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
        } catch (e: Exception) {
            // 다음 회차에 다시 꺼낸다.
            log.error("작업을 실행하는 중 예상하지 못한 오류", e)
        }
    }

    @Scheduled(initialDelayString = "\${ade.worker.initial-delay:0s}", fixedDelayString = "1m")
    fun openPullRequests() {
        try {
            openPendingPullRequests.execute()
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
        } catch (e: Exception) {
            log.error("남은 PR을 여는 중 예상하지 못한 오류", e)
        }
    }

    @Scheduled(initialDelayString = "\${ade.worker.initial-delay:0s}", fixedDelayString = "1m")
    fun recoverAbandoned() {
        try {
            val recovery: Recovery = recoverAbandonedTasks.execute()
            if (!recovery.isEmpty) {
                log.warn("실행의 끝을 저장하지 못한 작업: 다시 할 것 {}건, FAILED로 끝낸 것 {}건, 취소를 받아 둔 것 {}건", recovery.resumed, recovery.failed, recovery.canceled)
            }
        } catch (e: Exception) {
            log.error("끝을 저장하지 못한 작업을 정리하는 중 예상하지 못한 오류", e)
        }
    }
}
