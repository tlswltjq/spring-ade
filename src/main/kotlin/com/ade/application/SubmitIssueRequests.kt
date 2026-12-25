package com.ade.application

import com.ade.ConditionalOnWorker
import com.ade.domain.IssueRequestSubmitter
import org.springframework.stereotype.Service

// 기능: 이슈에 댓글로 맡긴 것을 작업으로 접수한다. 답은 SendReplies가 단다.
// 트랜잭션을 열지 않는다. GitHub를 부르는 동안 DB 연결을 잡지 않는다.
@Service
@ConditionalOnWorker
class SubmitIssueRequests(
    private val issueRequestSubmitter: IssueRequestSubmitter,
) {
    fun execute() = issueRequestSubmitter.submitAll()
}
