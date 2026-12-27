package com.ade.application

import com.ade.ConditionalOnAppMode
import com.ade.ConditionalOnWorker
import com.ade.domain.ClaimedVerification
import com.ade.domain.DiskGuard
import com.ade.domain.ProjectActivator
import com.ade.domain.VerificationQueue
import com.ade.domain.VerificationResult
import com.ade.domain.VerificationRunner
import org.springframework.stereotype.Service

// 기능: 기다리는 확인을 하나 꺼내 끝까지 실행한다. 통과하면 시작하라고 했으면 그 설정으로 일을 맡기 시작한다. 그 전에 끝을 저장하지 못한 확인을 끝낸다. 한 번에 thread 하나만 부른다.
// 트랜잭션을 열지 않는다. 검증이 오래 걸려, 단계를 맡은 Implement가 저장할 때만 연다.
@Service
@ConditionalOnAppMode
@ConditionalOnWorker
class RunNextVerification(
    private val verificationQueue: VerificationQueue,
    private val verificationRunner: VerificationRunner,
    private val projectActivator: ProjectActivator,
    private val diskGuard: DiskGuard,
) {
    // 끊긴 것으로 끝낸 확인의 수를 돌려준다.
    fun execute(): Int {
        val interrupted: Int = verificationQueue.finishInterrupted()
        // 디스크가 차 가면 새 작업처럼 기다린다.
        if (diskGuard.findShortage() != null) return interrupted
        val claimed: ClaimedVerification = verificationQueue.claim() ?: return interrupted
        try {
            // 서버가 멈추는 중이면 InterruptedException이다. RUNNING으로 두면 다음에 켰을 때 끝낸다.
            val result: VerificationResult? = verificationRunner.run(claimed)
            if (result != null) {
                verificationQueue.finish(claimed, result)
                projectActivator.activateIfRequested(claimed)
            }
        } finally {
            verificationQueue.close(claimed)
        }
        return interrupted
    }
}
