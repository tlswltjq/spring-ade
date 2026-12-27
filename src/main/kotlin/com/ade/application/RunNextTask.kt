package com.ade.application

import com.ade.ConditionalOnWorker
import com.ade.domain.AgentOutcome
import com.ade.domain.AttemptRunner
import com.ade.domain.CancelSignals
import com.ade.domain.ChangeVerifier
import com.ade.domain.ClaimedTask
import com.ade.domain.FixCause
import com.ade.domain.GoalPlanRecorder
import com.ade.domain.MergeReviewRecorder
import com.ade.domain.TaskClaimer
import com.ade.domain.TaskDeliverer
import com.ade.domain.TaskFixReader
import com.ade.domain.TaskInquirer
import com.ade.domain.TaskKind
import com.ade.domain.Verification
import org.springframework.beans.factory.ObjectProvider
import org.springframework.stereotype.Service

// 기능: 기다리는 작업을 하나 꺼내 끝까지 실행한다. 꺼낸 작업이 없으면 false다.
// 트랜잭션을 열지 않는다. agent 실행이 오래 걸려, 단계를 맡은 Implement가 저장할 때만 연다.
@Service
@ConditionalOnWorker
class RunNextTask(
    private val taskClaimer: TaskClaimer,
    private val attemptRunner: AttemptRunner,
    private val changeVerifier: ChangeVerifier,
    private val taskDeliverer: TaskDeliverer,
    private val taskFixReader: TaskFixReader,
    private val mergeReviewRecorder: MergeReviewRecorder,
    private val taskInquirer: TaskInquirer,
    private val cancelSignals: CancelSignals,
    // ade.mode=app에만 있다.
    private val goalPlanRecorder: ObjectProvider<GoalPlanRecorder>,
) {
    fun execute(): Boolean {
        val claimed: ClaimedTask = taskClaimer.claim() ?: return false
        try {
            run(claimed)
        } finally {
            cancelSignals.close(claimed.task.id, claimed.cancel)
        }
        return true
    }

    private fun run(claimed: ClaimedTask) {
        // 서버가 멈췄다 켜졌으면 agent는 이미 끝났을 수 있다. 그 뒤의 단계는 다시 해도 결과가 같다.
        val agentSucceeded: Boolean = claimed.assignment?.let { attemptRunner.run(claimed, it).outcome == AgentOutcome.SUCCEEDED } ?: true
        if (!agentSucceeded) return
        // Goal을 나누는 작업도 내보낼 것이 없다. 답만 읽는다.
        if (claimed.task.kind == TaskKind.PLAN) {
            goalPlanRecorder.getObject().record(claimed.task)
            return
        }
        // 병합 전 리뷰는 내보낼 것이 없다.
        if (taskFixReader.findCurrent(claimed.task)?.cause is FixCause.MergeReview) return mergeReviewRecorder.record(claimed.task)
        // 정하지 못한 것이 있으면 고친 것을 내보내지 않고 사람의 답을 기다린다.
        if (taskInquirer.ask(claimed.task)) return
        val verification: Verification = changeVerifier.verify(claimed) ?: return
        taskDeliverer.deliver(claimed, verification.noChange)
    }
}
