package com.ade.application

import com.ade.ConditionalOnWorker
import com.ade.domain.AnalysisClaimer
import com.ade.domain.AnalysisFinisher
import com.ade.domain.AnalysisJob
import com.ade.domain.AnalysisReader
import com.ade.domain.ClaimedAnalysis
import com.ade.domain.IssueAnalyzer
import org.springframework.stereotype.Service

// 기능: 기다리는 분석을 하나 꺼내 끝까지 실행한다. 그 전에 끝을 저장하지 못한 분석을 끝낸다. 한 번에 thread 하나만 부른다.
// 트랜잭션을 열지 않는다. 모델의 답을 오래 기다려, 단계를 맡은 Implement가 저장할 때만 연다.
@Service
@ConditionalOnWorker
class RunNextAnalysis(
    private val analysisClaimer: AnalysisClaimer,
    private val issueAnalyzer: IssueAnalyzer,
    private val analysisFinisher: AnalysisFinisher,
    private val analysisReader: AnalysisReader,
) {
    // 끊긴 것으로 끝낸 분석의 수를 돌려준다.
    fun execute(): Int {
        val interrupted: Int = analysisFinisher.finishInterrupted()
        val claimed: ClaimedAnalysis = analysisClaimer.claim() ?: return interrupted
        // 서버가 멈추는 중이면 InterruptedException이다. RUNNING으로 두면 다음에 켰을 때 끝낸다.
        val job = AnalysisJob(claimed.repository, claimed.analysis.issueNumber, claimed.assignment, claimed.earlier, canceled = { analysisReader.isCancelRequested(claimed.analysis.id) })
        analysisFinisher.finish(claimed, issueAnalyzer.analyze(job))
        return interrupted
    }
}
