package com.ade.storage

import com.ade.domain.PullRequestComment
import com.ade.domain.TaskId
import jakarta.persistence.EntityManager
import java.time.Instant
import org.springframework.stereotype.Repository

// Data Access 레이어. 서버가 PR에 달 댓글의 저장소다. table pull_request_comment를 읽고 쓴다. 쓰는 것은 부르는 쪽이 연 트랜잭션 안에서 한다.
@Repository
class PullRequestCommentRepository(
    private val pullRequestCommentJpaRepository: PullRequestCommentJpaRepository,
    private val entityManager: EntityManager,
) {
    fun append(comment: PullRequestComment) {
        entityManager.persist(PullRequestCommentEntity(comment.id, comment.taskId.value, comment.body, comment.createdAt, sentAt = null))
        entityManager.flush()
    }

    // since 뒤에 적었고 아직 달지 않은 것. 적은 차례대로다.
    fun findUnsent(since: Instant): List<PullRequestComment> = pullRequestCommentJpaRepository.findBySentAtIsNullAndCreatedAtAfterOrderByCreatedAt(since)
        .map { PullRequestComment(it.commentId, TaskId(it.taskId), it.body, it.createdAt) }

    fun markSent(id: String, sentAt: Instant) {
        pullRequestCommentJpaRepository.findById(id).orElseThrow().sentAt = sentAt
        entityManager.flush()
    }
}
