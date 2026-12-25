package com.ade.storage

import java.time.Instant
import org.springframework.data.jpa.repository.JpaRepository

interface ReplyJpaRepository : JpaRepository<ReplyEntity, String> {
    fun findBySentAtIsNullAndCreatedAtAfterOrderByCreatedAt(since: Instant): List<ReplyEntity>
}
