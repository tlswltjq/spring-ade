package com.ade.application

import com.ade.ConditionalOnWorker
import com.ade.domain.PullRequestCommenter
import com.ade.domain.PullRequestTracker
import org.springframework.stereotype.Service

// 기능: 열린 PR이 병합됐는지, 닫혔는지, 사람이 commit을 더했는지 기록하고, CI가 실패했거나 사람이 댓글로 시켰으면 고치기를 시작한다. 고친 결과를 PR에 댓글로 단다.
// 트랜잭션을 열지 않는다. GitHub를 부르는 동안 DB 연결을 잡지 않는다.
@Service
@ConditionalOnWorker
class TrackPullRequests(
    private val pullRequestTracker: PullRequestTracker,
    private val pullRequestCommenter: PullRequestCommenter,
) {
    fun execute() {
        pullRequestTracker.track()
        pullRequestCommenter.sendPending()
    }
}
