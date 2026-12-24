package com.ade.api

import com.ade.application.GetResources
import com.ade.domain.LastQuota
import com.ade.domain.ResourceState
import java.math.BigDecimal
import java.time.Instant
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.RestController

@RestController
class ResourceController(
    private val getResources: GetResources,
) {
    @GetMapping("/resources")
    fun getAll(): List<ResourceResponse> = getResources.execute().map { ResourceResponse.from(it) }
}

class ResourceResponse(
    val name: String,
    val type: String,
    val concurrency: Int,
    // 지금 실행 중인 시도와 분석의 수.
    val running: Int,
    val expiresAt: Instant?,
    // 구독이면 null이다.
    val budget: BudgetResponse?,
    // 마지막으로 읽은 한도. 읽은 적이 없으면 비어 있다.
    val quotas: List<LastQuotaResponse>,
    // 마지막으로 사용 한도에 걸린 것. 걸린 적이 없으면 null이다.
    val lastLimit: LastLimitResponse?,
) {
    companion object {
        fun from(state: ResourceState) = with(state) {
            ResourceResponse(
                name = resource.name,
                type = resource.type.name,
                concurrency = resource.concurrency,
                running = usage.running,
                expiresAt = resource.expiresAt,
                budget = resource.budgetUsd?.let { total ->
                    BudgetResponse(total, usage.reservedUsd, usage.chargedUsd, total - usage.reservedUsd - usage.chargedUsd)
                },
                quotas = quotas.map { LastQuotaResponse.from(it) },
                lastLimit = lastLimit?.let { LastLimitResponse(it.hitAt, it.expectedReset) },
            )
        }
    }
}

// 모두 추정이다. 실제 청구액은 API key를 만든 곳에서 본다.
class BudgetResponse(
    val totalUsd: BigDecimal,
    // 실행 중인 시도와 분석이 잡아 둔 금액.
    val reservedUsd: BigDecimal,
    val usedUsd: BigDecimal,
    // 실제로 쓴 것이 예약보다 많았으면 음수일 수 있다.
    val remainingUsd: BigDecimal,
)

class LastLimitResponse(
    val hitAt: Instant,
    // 이때부터 다시 쓴다. 초기화 시각을 읽지 못했으면 걸린 때부터 한 시간 뒤다.
    val pausedUntil: Instant,
)

class LastQuotaResponse(
    val window: String,
    val utilization: BigDecimal?,
    val status: String?,
    val resetsAt: Instant?,
    val readAt: Instant,
) {
    companion object {
        fun from(last: LastQuota) = with(last.quota) { LastQuotaResponse(window, lastUtilization, status, resetsAt, last.readAt) }
    }
}
