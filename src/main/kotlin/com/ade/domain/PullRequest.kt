package com.ade.domain

import java.time.Instant

// 작업이 연 PR. 서버가 GitHub에서 마지막으로 읽은 것이다.
class PullRequest(
    val taskId: TaskId,
    val number: Int,
    val state: PullRequestState,
    // PR의 마지막 commit. 아직 읽지 않았으면 없다.
    val headCommit: String?,
    // 마지막 commit의 CI. 아직 없으면 null이다.
    val ciStatus: CiStatus?,
    // 기준 branch와 충돌해 병합할 수 없다.
    val conflicted: Boolean,
    // 서버가 만들지 않은 commit의 수. 기준 branch를 합친 것은 세지 않는다.
    val personCommits: Int,
    // 아직 읽지 않았으면 서버가 PR을 열거나 찾은 때다. 읽으면 GitHub가 알려 준 때로 바꾼다.
    val openedAt: Instant,
    // 병합했거나 닫은 때. 열려 있으면 없다.
    val endedAt: Instant?,
    // 병합한 뒤 기준 branch에서 돈 CI. 병합하지 않았거나, 이것을 보기 전에 병합한 PR이면 없다. 없으면 확인하지 않은 것이지 통과한 것이 아니다.
    val baseCi: BaseCi? = null,
) {
    companion object {
        // PR의 주소는 번호로 끝난다. 예: https://github.com/owner/name/pull/12
        fun opened(taskId: TaskId, url: String, openedAt: Instant) =
            PullRequest(taskId, url.substringAfterLast('/').toInt(), PullRequestState.OPEN, headCommit = null, ciStatus = null, conflicted = false, personCommits = 0, openedAt, endedAt = null)
    }
}

class BaseCi(
    val status: AfterMerge,
    // 실패한 뒤 기준 branch의 CI가 다시 통과했다. FAILED일 때만 true일 수 있다.
    val isRecovered: Boolean = false,
    // 병합한 때.
    val since: Instant,
)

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
    val openedAt: Instant,
    // 열려 있으면 없다.
    val endedAt: Instant?,
    // PR이 마지막으로 바뀐 때. 댓글이 달려도 바뀐다.
    val updatedAt: Instant,
    // 기준 branch와 충돌하는지. GitHub가 아직 계산하지 않았으면 null이다. 조금 뒤에 읽으면 있다.
    val conflicted: Boolean? = null,
    val isDraft: Boolean = false,
    // PR을 보낸 기준 branch. 사람이 바꿀 수 있다.
    val baseBranch: String? = null,
    val mergeability: Mergeability = Mergeability.UNKNOWN,
    // 병합했으면 기준 브랜치에 생긴 commit.
    val mergeCommit: String? = null,
    val title: String = "",
    val body: String = "",
    // PR을 연 사람이나 bot의 이름. 지워진 계정이면 없다.
    val author: String? = null,
    // 사람이 아니라 bot이 열었다. 이름만으로는 알 수 없다. "[bot]"으로 끝나지 않는 것도 있다(예: Copilot).
    val isByBot: Boolean = false,
    val baseSha: String? = null,
    val authorId: Long? = null,
)

// GitHub에 열려 있는 PR의 목록에서 읽은 것.
class OpenPullRequest(
    val number: Int,
    val url: String,
    val title: String,
    // PR을 보낸 branch.
    val headBranch: String,
    // 같은 저장소의 branch에서 보냈는지. 그러려면 저장소에 쓸 수 있어야 한다. fork에서 보낸 것은 누구나 열 수 있다.
    val isFromSameRepository: Boolean,
    val isDraft: Boolean,
    val openedAt: Instant,
    val headSha: String? = null,
    val baseSha: String? = null,
)

// 지금 병합할 수 있는지 GitHub가 본 것. 저장소의 보호 규칙까지 본다.
enum class Mergeability {
    READY,
    // 보호 규칙이 막는다. 예: 사람의 승인이나 다른 검사가 필요하다.
    BLOCKED,
    // 병합할 수는 있지만 통과하지 못했거나 끝나지 않은 검사가 있다.
    UNSTABLE,
    // 아직 계산하지 않았다.
    UNKNOWN,
}
