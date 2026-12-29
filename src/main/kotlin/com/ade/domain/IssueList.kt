package com.ade.domain

import java.time.Duration
import java.time.Instant

// 저장소의 이슈를 골라 맡길 수 있게 읽는다. PR은 들지 않는다. 구현은 storage에 둔다.
// GitHub에 닿지 않으면 GitHubUnavailableException이다. 볼 권한이 없거나 저장소가 이슈를 쓰지 않으면 IllegalStateException이다.
interface IssueList {
    // 열린 이슈의 한 쪽. 새로 쓴 것부터다. page는 0부터 센다.
    fun findOpen(repository: RepositoryRef, page: Int): IssuePage

    // 열린 이슈를 새로 쓴 것부터 이어서 모두 읽는다. 아주 많으면 앞의 것만이다.
    fun findAllOpen(repository: RepositoryRef): List<ListedIssue>

    // 닫힌 이슈도 찾는다. 없거나 PR이면 null이다.
    fun find(repository: RepositoryRef, number: Int): ListedIssue?
}

class IssuePage(
    val issues: List<ListedIssue>,
    val hasNext: Boolean,
) {
    companion object {
        const val SIZE = 30
    }
}

// 목록에 보여 줄 이슈 하나. 본문은 읽지 않는다.
class ListedIssue(
    val number: Int,
    val title: String,
    // 저장소에 권한이 없는 사람의 이슈는 맡지 않는다(IssueAuthor.trusted). 서버가 만든 이슈는 맡는다.
    val author: IssueAuthor,
    val isOpen: Boolean,
    val updatedAt: Instant,
    // Goal 자신의 이슈다. 나누는 것은 서버가 하므로 작업이나 분석을 맡지 않는다(GoalIssueException).
    val isGoal: Boolean = false,
    // 하지 않기로 하고 닫았다(not planned나 duplicate). 끝내고 닫은 것이면 아니다.
    val isDeclined: Boolean = false,
) {
    val isAssignable: Boolean get() = author.trusted && !isGoal
}

// GitHub에서 이슈를 읽지 못했다.
class IssuesUnreadableException(
    // 기다렸다가 다시 하면 될 수 있다. 아니면 권한이나 저장소의 설정을 고쳐야 한다.
    val isTemporary: Boolean,
    // GitHub가 이만큼 기다리라고 했다.
    val retryAfter: Duration? = null,
) : RuntimeException()
