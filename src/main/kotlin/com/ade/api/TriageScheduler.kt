package com.ade.api

import com.ade.ConditionalOnAppMode
import com.ade.ConditionalOnWorker
import com.ade.application.CollectNewIssues
import com.ade.application.KeepNeedsHumanLabels
import com.ade.application.StartAssignedIssues
import com.ade.application.TriageNextIssue
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component

// Presentation 레이어. HTTP 요청 대신 시간이 Business를 호출한다. 멈추는 것은 WorkerScheduler가 한다.
// 접수와 분류와 답을 받는 것을 다른 thread에서 실행한다. 작업이 모두 돌고 있거나 분류가 오래 걸려도 새 이슈를 접수하고, 맡긴 이슈의 작업을 시작하고, 사람의 답을 받는다.
@Component
@ConditionalOnAppMode
@ConditionalOnWorker
class TriageScheduler(
    private val collectNewIssues: CollectNewIssues,
    private val startAssignedIssues: StartAssignedIssues,
    private val triageNextIssue: TriageNextIssue,
    private val keepNeedsHumanLabels: KeepNeedsHumanLabels,
) {
    private val log: Logger = LoggerFactory.getLogger(javaClass)

    @Scheduled(initialDelayString = "\${ade.worker.initial-delay:0s}", fixedDelayString = "\${ade.worker.pull-request-interval:1m}")
    fun collect() {
        run("새 이슈를 접수") { collectNewIssues.execute() }
        // 접수하지 못했어도 맡긴 이슈의 작업은 시작하거나 멈춘다.
        if (!Thread.currentThread().isInterrupted) run("맡긴 이슈의 작업을 시작") { startAssignedIssues.execute() }
    }

    // 하나만 둔다. 둘이 함께 돌면 서로 분류하던 것을 끊긴 것으로 본다(TriageFinisher.releaseInterrupted).
    @Scheduled(initialDelayString = "\${ade.worker.initial-delay:0s}", fixedDelayString = "\${ade.worker.interval:1s}")
    fun triage() {
        // 오류가 나도 꺼낸 이슈는 다음 회차에 다시 기다리게 한다.
        run("이슈를 분류") { triageNextIssue.execute() }
    }

    // 하나만 둔다. 둘이 함께 돌면 같은 라벨에 두 번 답한다.
    @Scheduled(initialDelayString = "\${ade.worker.initial-delay:0s}", fixedDelayString = "\${ade.worker.pull-request-interval:1m}")
    fun followAnswers() {
        run("needs-human 라벨을 확인") { keepNeedsHumanLabels.execute() }
    }

    private fun run(name: String, action: () -> Unit) {
        try {
            action()
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        } catch (e: Exception) {
            log.error("{}하는 중 예상하지 못한 오류", name, e)
        }
    }
}
