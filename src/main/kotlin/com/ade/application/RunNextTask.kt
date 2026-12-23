package com.ade.application

import com.ade.ConditionalOnWorker
import com.ade.domain.AgentOutcome
import com.ade.domain.AgentResult
import com.ade.domain.AttemptRunner
import com.ade.domain.ChangeVerifier
import com.ade.domain.CheckRun
import com.ade.domain.ClaimedTask
import com.ade.domain.TaskClaimer
import com.ade.domain.TaskDeliverer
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
) {
    fun execute(): Boolean {
        val claimed: ClaimedTask = taskClaimer.claim() ?: return false
        val result: AgentResult = attemptRunner.run(claimed)
        if (result.outcome == AgentOutcome.SUCCEEDED) {
            val passed: List<CheckRun> = changeVerifier.verify(claimed) ?: return true
            taskDeliverer.deliver(claimed.task, result.finalResponse, passed)
        }
        return true
    }
}
