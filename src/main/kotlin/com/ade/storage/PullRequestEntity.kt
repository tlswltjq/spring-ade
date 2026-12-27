package com.ade.storage

import jakarta.persistence.Column
import jakarta.persistence.Entity
import jakarta.persistence.Id
import jakarta.persistence.Table
import java.time.Instant

@Entity
@Table(name = "pull_request")
class PullRequestEntity(
    // 새 행은 PullRequestRepository가 EntityManager.persist로 넣는다(TaskEntity와 같은 이유).
    @Id
    @Column(name = "task_id", nullable = false, length = 36)
    val taskId: String,

    @Column(name = "pr_number", nullable = false)
    val prNumber: Int,

    @Column(name = "state", nullable = false, length = 20)
    var state: String,

    @Column(name = "head_commit", length = 64)
    var headCommit: String?,

    @Column(name = "ci_status", length = 20)
    var ciStatus: String?,

    @Column(name = "conflicted", nullable = false)
    var conflicted: Boolean,

    @Column(name = "person_commits", nullable = false)
    var personCommits: Int,

    @Column(name = "opened_at", nullable = false)
    var openedAt: Instant,

    @Column(name = "ended_at")
    var endedAt: Instant?,

    @Column(name = "checked_at")
    var checkedAt: Instant?,

    @Column(name = "comments_read_at")
    var commentsReadAt: Instant?,

    // 병합한 뒤의 CI는 읽기만 한다. BaseCiRepository가 쓴다.
    @Column(name = "after_status", length = 20, insertable = false, updatable = false)
    val afterStatus: String? = null,

    @Column(name = "after_since", insertable = false, updatable = false)
    val afterSince: Instant? = null,

    @Column(name = "after_recovered_at", insertable = false, updatable = false)
    val afterRecoveredAt: Instant? = null,
)
