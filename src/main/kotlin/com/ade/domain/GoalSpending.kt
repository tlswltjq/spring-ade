package com.ade.domain

import com.ade.storage.TaskAttemptRepository
import java.math.BigDecimal
import org.springframework.stereotype.Component

// Goal의 작업이 쓴 금액을 센다. 얼마인지 모르는 시도와 실행 중인 시도는 쓸 수 있던 만큼 쓴 것으로 본다.
// 새 시도를 만드는 쪽은 Goal을 잠그고 센다. 그래야 함께 시작하는 둘이 같은 남은 금액을 저마다 쓰지 않는다.
@Component
class GoalSpending(
    private val taskAttemptRepository: TaskAttemptRepository,
) {
    fun spentUsd(id: GoalId): BigDecimal = taskAttemptRepository.sumCosts(id)

    // 이미 넘었으면 0보다 작다.
    fun remainingUsd(goal: Goal): BigDecimal = goal.limits.budgetUsd - spentUsd(goal.id)

    // 새 시도를 시작할 만큼 남지 않았는지. 실행 중인 것이 상한보다 적게 쓰고 끝나면 다시 남을 수 있다.
    fun isExhausted(goal: Goal): Boolean = remainingUsd(goal) < MIN_REMAINING

    companion object {
        // 이보다 적게 남은 것으로는 일을 끝내지 못하고 도중에 멈춘다.
        private val MIN_REMAINING = BigDecimal.ONE
    }
}
