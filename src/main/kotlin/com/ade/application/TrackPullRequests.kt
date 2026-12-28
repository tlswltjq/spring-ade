package com.ade.application

import com.ade.ConditionalOnWorker
import com.ade.domain.BaseCiWatcher
import com.ade.domain.MergeWatcher
import com.ade.domain.OutsidePullRequestFinder
import com.ade.domain.PullRequestTracker
import org.springframework.stereotype.Service

// 기능: 열린 PR이 병합됐는지, 닫혔는지, 사람이 commit을 더했는지 기록하고, CI가 실패했거나 사람이 댓글로 시켰으면 고치기를 시작한다. 규칙에 맞는 것은 병합하고, 병합한 뒤의 CI를 본다. 밖에서 연 PR도 찾아 판정한다.
// 트랜잭션을 열지 않는다. GitHub를 부르는 동안 DB 연결을 잡지 않는다.
@Service
@ConditionalOnWorker
class TrackPullRequests(
    private val pullRequestTracker: PullRequestTracker,
    private val mergeWatcher: MergeWatcher,
    private val outsidePullRequestFinder: OutsidePullRequestFinder,
    private val baseCiWatcher: BaseCiWatcher,
) {
    fun execute() {
        // 병합한 것에 문제가 있으면 다음 것을 병합하기 전에 멈춘다.
        mergeWatcher.watch()
        outsidePullRequestFinder.find()
        pullRequestTracker.track()
        baseCiWatcher.watch()
    }
}
