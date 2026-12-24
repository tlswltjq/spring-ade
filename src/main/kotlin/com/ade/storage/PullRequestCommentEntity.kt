package com.ade.storage

import jakarta.persistence.Column
import jakarta.persistence.Entity
import jakarta.persistence.Id
import jakarta.persistence.Table
import java.time.Instant

@Entity
@Table(name = "pull_request_comment")
class PullRequestCommentEntity(
    // 새 행은 PullRequestCommentRepository가 EntityManager.persist로 넣는다(TaskEntity와 같은 이유).
    @Id
    @Column(name = "id", nullable = false, length = 36)
    val commentId: String,

    @Column(name = "task_id", nullable = false, length = 36)
    val taskId: String,

    @Column(name = "body", nullable = false, columnDefinition = "mediumtext")
    val body: String,

    @Column(name = "created_at", nullable = false)
    val createdAt: Instant,

    @Column(name = "sent_at")
    var sentAt: Instant?,
)
