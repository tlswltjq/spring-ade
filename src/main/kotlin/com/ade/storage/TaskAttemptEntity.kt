package com.ade.storage

import jakarta.persistence.CollectionTable
import jakarta.persistence.Column
import jakarta.persistence.ElementCollection
import jakarta.persistence.Entity
import jakarta.persistence.Id
import jakarta.persistence.JoinColumn
import jakarta.persistence.OrderBy
import jakarta.persistence.OrderColumn
import jakarta.persistence.Table
import java.math.BigDecimal
import java.time.Instant

// DB가 계산하는 column active는 여기에 두지 않는다. 유일 제약에만 쓰이고 앱은 읽지 않는다.
@Entity
@Table(name = "task_attempt")
class TaskAttemptEntity(
    // 앱이 만든 값을 그대로 쓴다. 새 행은 TaskAttemptRepository가 EntityManager.persist로 넣는다(TaskEntity와 같은 이유).
    @Id
    @Column(name = "id", nullable = false, length = 36)
    val attemptId: String,

    @Column(name = "task_id", nullable = false, length = 36)
    val taskId: String,

    @Column(name = "attempt_number", nullable = false)
    val attemptNumber: Int,

    @Column(name = "status", nullable = false, length = 20)
    var status: String,

    @Column(name = "agent_name", nullable = false, length = 100)
    val agentName: String,

    // 에이전트를 설정 파일에 적던 때의 시도면 없다.
    @Column(name = "agent_version")
    val agentVersion: Int?,

    @Column(name = "executor", nullable = false, length = 30)
    val executor: String,

    @Column(name = "model", nullable = false, length = 100)
    val model: String,

    @Column(name = "resource_name", nullable = false, length = 100)
    val resourceName: String,

    // 앞의 에이전트 대신 이어 맡았으면 그 이유. V56 전의 시도에는 자원을 고른 이유가 있다.
    @Column(name = "resource_reason", length = 1000)
    val resourceReason: String?,

    @Column(name = "billing", nullable = false, length = 20)
    val billing: String,

    // 실행한 Docker image. container를 띄우지 못했으면 없다.
    @Column(name = "image", length = 300)
    var image: String?,

    @Column(name = "cli_version", length = 50)
    var cliVersion: String?,

    @Column(name = "session_id", length = 100)
    var sessionId: String?,

    @Column(name = "started_at", nullable = false)
    val startedAt: Instant,

    @Column(name = "finished_at")
    var finishedAt: Instant?,

    @Column(name = "failure_reason", length = 1000)
    var failureReason: String?,

    @Column(name = "final_response", columnDefinition = "mediumtext")
    var finalResponse: String?,

    // 사용량을 끝까지 셌는지. 사용량을 읽지 못했으면 없다.
    @Column(name = "usage_complete")
    var usageComplete: Boolean?,

    // 예산이 있는 자원이면 시작할 때 예약한 금액과, 끝난 뒤 예산에서 뺀 금액.
    @Column(name = "reserved_usd", precision = 12, scale = 6)
    val reservedUsd: BigDecimal?,

    @Column(name = "charged_usd", precision = 12, scale = 6)
    var chargedUsd: BigDecimal? = null,

    // 이 시도가 쓸 수 있던 금액. 적기 전의 시도면 없다.
    @Column(name = "limit_usd", precision = 12, scale = 6)
    var limitUsd: BigDecimal? = null,

    @Column(name = "rejected", nullable = false)
    var rejected: Boolean = false,

    @Column(name = "found_no_changes", nullable = false)
    var foundNoChanges: Boolean = false,

    @Column(name = "check_failure", columnDefinition = "mediumtext")
    var checkFailure: String? = null,

    @Column(name = "fix_number", nullable = false)
    val fixNumber: Int = 0,

    // 서버가 검증한 때. 하지 않았거나 적기 전의 시도면 아래의 둘까지 없다.
    @Column(name = "verified_at")
    var verifiedAt: Instant? = null,

    @Column(name = "changed_files")
    var changedFiles: Int? = null,

    @Column(name = "check_skip", length = 20)
    var checkSkip: String? = null,

    @Column(name = "pushed_commit", length = 64)
    var pushedCommit: String? = null,
) {
    @Column(name = "review_parts", columnDefinition = "mediumtext")
    var reviewParts: String? = null

    @ElementCollection
    @CollectionTable(name = "task_attempt_usage", joinColumns = [JoinColumn(name = "attempt_id")])
    @OrderBy("model")
    val usages: MutableList<TaskAttemptUsage> = mutableListOf()

    @ElementCollection
    @CollectionTable(name = "task_attempt_quota", joinColumns = [JoinColumn(name = "attempt_id")])
    @OrderBy("window")
    val quotas: MutableList<TaskAttemptQuota> = mutableListOf()

    @ElementCollection
    @CollectionTable(name = "task_attempt_check", joinColumns = [JoinColumn(name = "attempt_id")])
    @OrderColumn(name = "check_order")
    val checks: MutableList<TaskAttemptCheck> = mutableListOf()
}
