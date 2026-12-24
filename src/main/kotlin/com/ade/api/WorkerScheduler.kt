package com.ade.api

import com.ade.ConditionalOnWorker
import com.ade.application.OpenPendingPullRequests
import com.ade.application.RecoverAbandonedTasks
import com.ade.application.RunNextTask
import com.ade.domain.Recovery
import java.time.Duration
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.context.annotation.Configuration
import org.springframework.scheduling.annotation.EnableScheduling
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.scheduling.annotation.SchedulingConfigurer
import org.springframework.scheduling.config.FixedDelayTask
import org.springframework.scheduling.config.ScheduledTaskRegistrar

// Presentation 레이어. HTTP 요청 대신 시간이 Business를 호출한다.
// ade.worker.concurrency만큼의 worker가 저마다 기다리는 작업을 하나씩 꺼내 끝까지 실행하고, 그때마다 ade.worker.interval만큼 쉰다.
// 남은 일을 정리하는 것은 다른 thread에서 돈다(AdeConfiguration.schedulerThreads).
@Configuration(proxyBeanMethods = false)
@EnableScheduling
@ConditionalOnWorker
class WorkerScheduler(
    private val runNextTask: RunNextTask,
    private val openPendingPullRequests: OpenPendingPullRequests,
    private val recoverAbandonedTasks: RecoverAbandonedTasks,
    @param:Value("\${ade.worker.concurrency:1}") private val concurrency: Int,
    @param:Value("\${ade.worker.interval:1s}") private val interval: Duration,
    // 테스트가 첫 회차를 미룰 때 쓴다.
    @param:Value("\${ade.worker.initial-delay:0s}") private val initialDelay: Duration,
) : SchedulingConfigurer {
    private val log: Logger = LoggerFactory.getLogger(javaClass)

    override fun configureTasks(registrar: ScheduledTaskRegistrar) =
        repeat(concurrency) { registrar.addFixedDelayTask(FixedDelayTask(::run, interval, initialDelay)) }

    private fun run() {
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
