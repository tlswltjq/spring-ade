package com.ade.storage

import jakarta.persistence.Column
import jakarta.persistence.Entity
import jakarta.persistence.Id
import jakarta.persistence.Table
import java.time.Instant

@Entity
@Table(name = "reply")
class ReplyEntity(
    // 새 행은 ReplyRepository가 EntityManager.persist로 넣는다(TaskEntity와 같은 이유).
    @Id
    @Column(name = "id", nullable = false, length = 36)
    val replyId: String,

    @Column(name = "repo", nullable = false, length = 200)
    val repo: String,

    @Column(name = "issue_number", nullable = false)
    val issueNumber: Int,

    @Column(name = "body", nullable = false, columnDefinition = "mediumtext")
    val body: String,

    @Column(name = "created_at", nullable = false)
    val createdAt: Instant,

    @Column(name = "sent_at")
    var sentAt: Instant?,

    @Column(name = "project_id", length = 36)
    val projectId: String?,
)
