package com.ade.domain

import java.time.Instant

// 작업이 연 PR. 서버가 GitHub에서 마지막으로 읽은 것이다.
class PullRequest(
    val taskId: TaskId,
    val number: Int,
    val state: PullRequestState,
    // PR의 마지막 commit. 아직 읽지 않았으면 없다.
    val headCommit: String?,
    // 서버가 만들지 않은 commit의 수. 기준 branch를 합친 것은 세지 않는다.
    val personCommits: Int,
    val openedAt: Instant,
    // 병합했거나 닫은 때. 열려 있으면 없다.
    val endedAt: Instant?,
) {
    companion object {
        // PR의 주소는 번호로 끝난다. 예: https://github.com/owner/name/pull/12
        fun opened(taskId: TaskId, url: String, openedAt: Instant) =
            PullRequest(taskId, url.substringAfterLast('/').toInt(), PullRequestState.OPEN, headCommit = null, personCommits = 0, openedAt, endedAt = null)
    }
}

enum class PullRequestState {
    OPEN,
    MERGED,
    // 병합하지 않고 닫았다.
    CLOSED,
}

// GitHub에 지금 있는 PR.
class PullRequestSnapshot(
    val state: PullRequestState,
    val headCommit: String,
    // 열려 있으면 없다.
    val endedAt: Instant?,
)
