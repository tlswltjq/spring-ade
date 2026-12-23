package com.ade.storage

import com.ade.domain.ModelUsage
import com.ade.domain.QuotaUsage
import jakarta.persistence.Column
import jakarta.persistence.Embeddable
import java.math.BigDecimal
import java.time.Instant

// 시도가 쓴 token. 모델마다 한 행이다. table task_attempt_usage. TaskAttemptEntity와 함께 저장한다.
@Embeddable
class TaskAttemptUsage(
    @Column(name = "model", nullable = false, length = 100)
    val model: String,

    @Column(name = "input_tokens", nullable = false)
    val inputTokens: Long,

    @Column(name = "output_tokens", nullable = false)
    val outputTokens: Long,

    @Column(name = "cache_read_tokens", nullable = false)
    val cacheReadTokens: Long,

    @Column(name = "cache_write_tokens", nullable = false)
    val cacheWriteTokens: Long,

    @Column(name = "estimated_cost_usd", precision = 12, scale = 6)
    val estimatedCostUsd: BigDecimal?,
) {
    fun toUsage() = ModelUsage(model, inputTokens, outputTokens, cacheReadTokens, cacheWriteTokens, estimatedCostUsd)

    companion object {
        fun from(usage: ModelUsage) = with(usage) {
            TaskAttemptUsage(model, inputTokens, outputTokens, cacheReadTokens, cacheWriteTokens, estimatedCostUsd)
        }
    }
}

// 시도에서 읽은 한도. 한도의 종류마다 한 행이다. table task_attempt_quota.
@Embeddable
class TaskAttemptQuota(
    @Column(name = "quota_window", nullable = false, length = 50)
    val window: String,

    @Column(name = "first_utilization", precision = 9, scale = 6)
    val firstUtilization: BigDecimal?,

    @Column(name = "last_utilization", precision = 9, scale = 6)
    val lastUtilization: BigDecimal?,

    @Column(name = "status", length = 50)
    val status: String?,

    @Column(name = "resets_at")
    val resetsAt: Instant?,
) {
    fun toQuota() = QuotaUsage(window, firstUtilization, lastUtilization, status, resetsAt)

    companion object {
        fun from(quota: QuotaUsage) = with(quota) { TaskAttemptQuota(window, firstUtilization, lastUtilization, status, resetsAt) }
    }
}
