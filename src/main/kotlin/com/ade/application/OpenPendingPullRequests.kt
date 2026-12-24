package com.ade.application

import com.ade.ConditionalOnWorker
import com.ade.domain.PullRequestOpener
import org.springframework.stereotype.Service

// 기능: push했지만 PR이 없는 작업의 PR을 연다.
// 트랜잭션을 열지 않는다. GitHub를 부르는 동안 DB 연결을 잡지 않는다.
@Service
@ConditionalOnWorker
class OpenPendingPullRequests(
    private val pullRequestOpener: PullRequestOpener,
) {
    fun execute() = pullRequestOpener.openPending()
}
