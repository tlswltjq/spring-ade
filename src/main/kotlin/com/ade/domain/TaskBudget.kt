package com.ade.domain

import java.math.BigDecimal
import java.math.RoundingMode

// 설정 ade.worker에서 만든다(AdeConfiguration).
class TaskBudgetPolicy(
    // 작업 하나에 쓰는 추정 비용의 상한. 처음 실행과 스스로 고치는 실행을 모두 더한다. 사람이 다시 시키면 그때부터 새로 센다.
    val limitUsd: BigDecimal,
) {
    init {
        // agent에 센트까지만 넘긴다(AgentProfile.budgetUsd).
        require(limitUsd >= MIN_LIMIT) { "ade.worker.task-budget-usd는 0.01 이상이어야 합니다." }
    }

    companion object {
        private val MIN_LIMIT = BigDecimal("0.01")
    }
}

// 작업 하나의 금액 상한과 지금까지 쓴 것.
class TaskBudget(
    private val limitUsd: BigDecimal,
    // 얼마를 썼는지 모르는 시도는 들지 않는다. 예: 실행 중에 서버가 멈췄다.
    private val spentUsd: BigDecimal,
) {
    private val remainingUsd: BigDecimal = (limitUsd - spentUsd).setScale(2, RoundingMode.DOWN)

    // 조금 남은 것으로 실행하면 일을 끝내지 못하고, 도중에 멈춰 앞에서 고친 것까지 버린다. 그럴 바에는 실행하지 않는다.
    val isSpent: Boolean = remainingUsd < limitUsd * MIN_REMAINING_RATIO || remainingUsd.signum() <= 0

    val description: String = "작업 하나에 쓰는 금액의 상한 ${limitUsd.toPlainString()}달러 가운데 ${spentUsd.setScale(2, RoundingMode.HALF_UP).toPlainString()}달러를 썼습니다."

    // 남은 만큼만 쓰게 한 에이전트.
    fun limit(agent: RegisteredAgent): RegisteredAgent =
        if (!limits(agent)) agent else RegisteredAgent(agent.version, agent.profile.copy(budgetUsd = remainingUsd), agent.registeredAt)

    fun limits(agent: RegisteredAgent): Boolean = remainingUsd < agent.profile.budgetUsd

    companion object {
        private val MIN_REMAINING_RATIO = BigDecimal("0.1")
    }
}
