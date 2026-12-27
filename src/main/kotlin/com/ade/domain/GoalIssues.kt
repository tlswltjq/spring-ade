package com.ade.domain

import java.time.Instant

// GitHub에 이슈를 만들고 닫는다. 호출은 storage의 구현이 한다.
// GitHub에 닿지 않아 됐는지 모르면 GitHubUnavailableException, GitHub가 거절했으면 IssueRefusedException이다.
interface GoalIssues {
    // 만든 이슈의 번호. 표시(mark)는 부르는 쪽이 body의 맨 앞에 넣는다.
    fun create(repository: RepositoryRef, title: String, body: String): Int

    // 본문이 mark로 시작하는 이슈의 번호. since의 조금 전부터 만들었거나 바뀐 것을 닫힌 것까지 끝까지 읽는다. 여럿이면 가장 먼저 만든 것이다. 끝까지 읽어도 없으면 null이다.
    // 표시는 남이 베낄 수 있어, 이 서버의 App이 since 무렵이나 그 뒤에 만든 것만 본다. 끝까지 읽지 못했으면 GitHubUnavailableException이다.
    // GitHub의 목록은 방금 만든 이슈를 늦게 보여 준다. 만들라고 한 뒤 바로 부르지 않는다.
    fun findByMark(repository: RepositoryRef, mark: String, since: Instant): Int?

    // 이미 닫혔거나 없어진 이슈면 그대로 둔다. done이 아니면 하지 않기로 한 것(not planned)으로 닫는다.
    fun close(repository: RepositoryRef, number: Int, done: Boolean)
}

// GitHub가 거절했다. 예: 권한이 없거나 저장소가 이슈를 쓰지 않는다. 다시 해도 같을 수 있다.
class IssueRefusedException(val reason: String) : RuntimeException(reason)
