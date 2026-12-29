package com.ade.application

import com.ade.ConditionalOnAppMode
import com.ade.ConditionalOnWorker
import com.ade.domain.ClaimedTriage
import com.ade.domain.IssueTriager
import com.ade.domain.TriageClaimer
import com.ade.domain.TriageFinisher
import com.ade.domain.TriageLabeler
import org.springframework.stereotype.Service

// 기능: 기다리는 이슈를 하나 꺼내 분류하고, 결과를 라벨과 댓글로 알린다. 한 번에 thread 하나만 부른다.
// 트랜잭션을 열지 않는다. 모델의 답을 기다리므로, 저장하는 Implement가 저장할 때만 연다.
@Service
@ConditionalOnAppMode
@ConditionalOnWorker
class TriageNextIssue(
    private val triageClaimer: TriageClaimer,
    private val issueTriager: IssueTriager,
    private val triageFinisher: TriageFinisher,
    private val triageLabeler: TriageLabeler,
) {
    // 분류할 것이 없었으면 false다.
    fun execute(): Boolean {
        triageFinisher.releaseInterrupted()
        val claimed: ClaimedTriage = triageClaimer.claim() ?: return false
        triageFinisher.finish(claimed, issueTriager.triage(claimed))
        triageLabeler.label(claimed.triage.id)
        return true
    }
}
