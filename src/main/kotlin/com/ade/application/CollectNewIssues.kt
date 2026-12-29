package com.ade.application

import com.ade.ConditionalOnAppMode
import com.ade.ConditionalOnWorker
import com.ade.domain.IssueCollector
import com.ade.domain.TriageLabeler
import org.springframework.stereotype.Service

// 기능: 새로 등록된 이슈를 분류할 것으로 접수한다. 분류는 끝났지만 라벨을 붙이지 못한 이슈에 다시 붙인다.
@Service
@ConditionalOnAppMode
@ConditionalOnWorker
class CollectNewIssues(
    private val issueCollector: IssueCollector,
    private val triageLabeler: TriageLabeler,
) {
    fun execute() {
        triageLabeler.labelPending()
        issueCollector.collect()
    }
}
