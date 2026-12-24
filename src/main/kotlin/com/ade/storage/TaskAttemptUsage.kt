package com.ade.storage

import com.ade.domain.ModelUsage
import com.ade.domain.QuotaUsage
import jakarta.persistence.Column
import jakarta.persistence.Embeddable
import java.math.BigDecimal
import java.math.RoundingMode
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
        private val MAX_COST = BigDecimal(1_000_000)

        // CLI가 보낸 값이 column에 들어가지 않으면 비워 둔다. 이름이 들어가지 않으면 null이다.
        // 저장에 실패하면 끝난 작업의 결과까지 남지 않는다.
        fun from(usage: ModelUsage): TaskAttemptUsage? = with(usage) {
            if (model.length > 100) return null
            TaskAttemptUsage(
                model, inputTokens, outputTokens, cacheReadTokens, cacheWriteTokens,
                estimatedCostUsd?.setScale(6, RoundingMode.HALF_UP)?.takeIf { it.signum() >= 0 && it < MAX_COST },
            )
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

    // 시도의 값과 같다. 자원마다 마지막으로 읽은 한도를 빨리 찾는 데 쓴다(ResourceRepository).
    @Column(name = "resource_name", nullable = false, length = 100)
    val resourceName: String,

    @Column(name = "finished_at", nullable = false)
    val finishedAt: Instant,
) {
    fun toQuota() = QuotaUsage(window, firstUtilization, lastUtilization, status, resetsAt)

    companion object {
        private val MAX_UTILIZATION = BigDecimal(1000)

        // 들어가지 않는 값은 TaskAttemptUsage와 같게 다룬다.
        fun from(quota: QuotaUsage, resourceName: String, finishedAt: Instant): TaskAttemptQuota? = with(quota) {
            if (window.length > 50) return null
            TaskAttemptQuota(window, storable(firstUtilization), storable(lastUtilization), status?.takeIf { it.length <= 50 }, resetsAt, resourceName, finishedAt)
        }

        private fun storable(utilization: BigDecimal?): BigDecimal? =
            utilization?.setScale(6, RoundingMode.HALF_UP)?.takeIf { it.signum() >= 0 && it < MAX_UTILIZATION }
    }
}
