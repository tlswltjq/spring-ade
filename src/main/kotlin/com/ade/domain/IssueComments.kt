package com.ade.domain

import java.time.Instant

// 저장소의 이슈와 PR에 달린 댓글 하나.
class PostedComment(
    val issueNumber: Int,
    val isPullRequest: Boolean,
    val remark: Remark,
    // 고쳐 쓰면 바뀐다.
    val updatedAt: Instant,
)

// 이슈의 댓글. GitHub는 PR도 이슈로 다뤄, PR에도 이것으로 답한다. 호출은 storage의 구현이 한다. 테스트에서는 가짜 구현을 쓴다.
interface IssueComments {
    // since나 그 뒤에 쓰거나 고친 저장소의 댓글 모두. 바뀐 차례대로다. review와 줄에 단 댓글은 없다.
    fun findSince(repository: RepositoryRef, since: Instant): List<PostedComment>

    // 이슈나 PR 하나에 단 댓글 모두. 쓴 차례대로다. review와 줄에 단 댓글은 없다. 이슈가 없어졌으면 IllegalStateException이다.
    fun findOn(repository: RepositoryRef, number: Int): List<PostedComment>

    // GitHub의 시계로 지금. 초 단위다. GitHub에 닿지 않으면 GitHubUnavailableException, 저장소를 볼 수 없으면 IllegalStateException이다.
    fun currentTime(repository: RepositoryRef): Instant

    // 이슈나 PR에 이 표시가 든 댓글이 있는지.
    fun contains(repository: RepositoryRef, number: Int, mark: String): Boolean

    fun write(repository: RepositoryRef, number: Int, body: String)
}
