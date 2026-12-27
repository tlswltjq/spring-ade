package com.ade.api

import com.ade.ConditionalOnWorker
import com.ade.application.CollectIssueTitles
import com.ade.application.CompareConflicts
import com.ade.application.ConfirmRestoredTasks
import com.ade.application.OpenPendingPullRequests
import com.ade.application.RecoverAbandonedTasks
import com.ade.application.RunNextAnalysis
import com.ade.application.RunNextTask
import com.ade.application.SendReplies
import com.ade.application.SubmitIssueRequests
import com.ade.application.TrackPullRequests
import com.ade.domain.Recovery
import java.time.Duration
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.context.annotation.Configuration
import org.springframework.context.event.ContextClosedEvent
import org.springframework.context.event.EventListener
import org.springframework.scheduling.annotation.EnableScheduling
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.scheduling.annotation.SchedulingConfigurer
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler
import org.springframework.scheduling.config.FixedDelayTask
import org.springframework.scheduling.config.ScheduledTaskRegistrar

// Presentation 레이어. HTTP 요청 대신 시간이 Business를 호출한다.
// ade.worker.concurrency만큼의 worker가 저마다 기다리는 작업을 하나씩 꺼내 끝까지 실행하고, 그때마다 ade.worker.interval만큼 쉰다.
// 분석은 하나씩, 작업과 다른 thread에서 실행한다. 작업이 자리를 모두 써도 기다리지 않는다.
// 남은 일을 정리하는 것은 다른 thread에서 돈다(AdeConfiguration.schedulerThreads).
@Configuration(proxyBeanMethods = false)
@EnableScheduling
@ConditionalOnWorker
class WorkerScheduler(
    private val runNextTask: RunNextTask,
    private val runNextAnalysis: RunNextAnalysis,
    private val confirmRestoredTasks: ConfirmRestoredTasks,
    private val openPendingPullRequests: OpenPendingPullRequests,
    private val trackPullRequests: TrackPullRequests,
    private val compareConflicts: CompareConflicts,
    private val submitIssueRequests: SubmitIssueRequests,
    private val collectIssueTitles: CollectIssueTitles,
    private val sendReplies: SendReplies,
    private val recoverAbandonedTasks: RecoverAbandonedTasks,
    private val scheduler: ThreadPoolTaskScheduler,
    @param:Value("\${ade.worker.concurrency:1}") private val concurrency: Int,
    @param:Value("\${ade.worker.interval:1s}") private val interval: Duration,
    // 테스트가 첫 회차를 미룰 때 쓴다.
    @param:Value("\${ade.worker.initial-delay:0s}") private val initialDelay: Duration,
) : SchedulingConfigurer {
    private val log: Logger = LoggerFactory.getLogger(javaClass)

    override fun configureTasks(registrar: ScheduledTaskRegistrar) {
        repeat(concurrency) { registrar.addFixedDelayTask(FixedDelayTask(::run, interval, initialDelay)) }
        // 하나만 둔다. RUNNING으로 남은 분석을 끊긴 것으로 보기 때문이다(RunNextAnalysis).
        registrar.addFixedDelayTask(FixedDelayTask(::analyze, interval, initialDelay))
    }

    // 서버가 멈추기 시작하면 하던 일을 바로 끊는다(interrupt). 그대로 두면 Spring이 30초를 기다리고 그동안 agent가 token을 쓴다.
    // Spring은 끊긴 일이 container를 지우고 끝날 때까지 30초까지 기다린다. 끊긴 작업은 다시 켰을 때 이어 간다(InterruptedTaskStartup).
    @EventListener(ContextClosedEvent::class)
    fun stop() {
        scheduler.scheduledThreadPoolExecutor.shutdownNow()
    }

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

    private fun analyze() {
        try {
            val interrupted: Int = runNextAnalysis.execute()
            if (interrupted > 0) log.warn("결과를 저장하지 못한 분석을 끝냈다: {}건", interrupted)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
        } catch (e: Exception) {
            // 꺼낸 분석이 있으면 다음 회차에 INTERRUPTED로 끝낸다.
            log.error("분석을 실행하는 중 예상하지 못한 오류", e)
        }
    }

    @Scheduled(initialDelayString = "\${ade.worker.initial-delay:0s}", fixedDelayString = "1m")
    fun openPullRequests() {
        try {
            confirmRestoredTasks.execute()
            openPendingPullRequests.execute()
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
        } catch (e: Exception) {
            log.error("남은 PR을 여는 중 예상하지 못한 오류", e)
        }
    }

    @Scheduled(initialDelayString = "\${ade.worker.initial-delay:0s}", fixedDelayString = "\${ade.worker.pull-request-interval:1m}")
    fun trackPullRequests() {
        try {
            trackPullRequests.execute()
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
        } catch (e: Exception) {
            log.error("PR이 어떻게 됐는지 읽는 중 예상하지 못한 오류", e)
        }
    }

    @Scheduled(initialDelayString = "\${ade.worker.initial-delay:0s}", fixedDelayString = "\${ade.worker.pull-request-interval:1m}")
    fun compareConflicts() {
        try {
            compareConflicts.execute()
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
        } catch (e: Exception) {
            log.error("충돌한 PR을 견주는 중 예상하지 못한 오류", e)
        }
    }

    @Scheduled(initialDelayString = "\${ade.worker.initial-delay:0s}", fixedDelayString = "\${ade.worker.pull-request-interval:1m}")
    fun submitIssueRequests() {
        try {
            submitIssueRequests.execute()
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
        } catch (e: Exception) {
            log.error("이슈에 댓글로 맡긴 것을 접수하는 중 예상하지 못한 오류", e)
        }
    }

    @Scheduled(initialDelayString = "\${ade.worker.initial-delay:0s}", fixedDelayString = "\${ade.worker.pull-request-interval:1m}")
    fun collectIssueTitles() {
        try {
            collectIssueTitles.execute()
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
        } catch (e: Exception) {
            log.error("이슈의 제목을 읽는 중 예상하지 못한 오류", e)
        }
    }

    @Scheduled(initialDelayString = "\${ade.worker.initial-delay:0s}", fixedDelayString = "\${ade.worker.pull-request-interval:1m}")
    fun sendReplies() {
        try {
            sendReplies.execute()
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
        } catch (e: Exception) {
            log.error("댓글로 답하는 중 예상하지 못한 오류", e)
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
