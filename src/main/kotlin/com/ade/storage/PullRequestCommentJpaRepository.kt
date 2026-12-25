package com.ade.storage

import java.time.Instant
import org.springframework.data.jpa.repository.JpaRepository

interface PullRequestCommentJpaRepository : JpaRepository<PullRequestCommentEntity, String> {
    fun findBySentAtIsNullAndCreatedAtAfterOrderByCreatedAt(since: Instant): List<PullRequestCommentEntity>
}
