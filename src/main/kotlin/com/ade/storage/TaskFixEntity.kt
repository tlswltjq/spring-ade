package com.ade.storage

import jakarta.persistence.Column
import jakarta.persistence.Embeddable
import jakarta.persistence.EmbeddedId
import jakarta.persistence.Entity
import jakarta.persistence.Table
import java.io.Serializable
import java.time.Instant

@Entity
@Table(name = "task_fix")
class TaskFixEntity(
    // 새 행은 TaskFixRepository가 EntityManager.persist로 넣는다(TaskEntity와 같은 이유).
    @EmbeddedId
    val id: TaskFixId,

    @Column(name = "head_commit", nullable = false, length = 64)
    val headCommit: String,

    @Column(name = "kind", nullable = false, length = 20)
    val kind: String,

    @Column(name = "failed_jobs", length = 1000)
    val failedJobs: String?,

    @Column(name = "failure_log", columnDefinition = "mediumtext")
    val failureLog: String?,

    @Column(name = "request_url", length = 500)
    val requestUrl: String?,

    @Column(name = "request_author", length = 100)
    val requestAuthor: String?,

    @Column(name = "request_remarks", columnDefinition = "mediumtext")
    val requestRemarks: String?,

    @Column(name = "request_text", columnDefinition = "mediumtext")
    val requestText: String?,

    @Column(name = "reviewer", length = 50)
    val reviewer: String?,

    @Column(name = "base_branch", length = 200)
    val baseBranch: String?,

    @Column(name = "deep_for", length = 1000)
    val deepFor: String?,

    @Column(name = "created_at", nullable = false)
    val createdAt: Instant,

    @Column(name = "result", length = 20)
    var result: String?,

    @Column(name = "grade", length = 2)
    var grade: String?,

    @Column(name = "finished_at")
    var finishedAt: Instant?,

    @Column(name = "report", columnDefinition = "mediumtext")
    var report: String?,
) {
    companion object {
        // failed_jobs column의 길이. 넘으면 잘라서 저장한다.
        const val MAX_FAILED_JOBS_LENGTH = 1000

        // deep_for column의 길이. 파일의 이름이 길면 넘을 수 있다.
        const val MAX_DEEP_FOR_LENGTH = 1000
    }
}

@Embeddable
data class TaskFixId(
    @Column(name = "task_id", nullable = false, length = 36)
    val taskId: String,

    @Column(name = "fix_number", nullable = false)
    val fixNumber: Int,
) : Serializable
