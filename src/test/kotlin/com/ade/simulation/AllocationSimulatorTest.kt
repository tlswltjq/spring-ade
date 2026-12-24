package com.ade.simulation

import com.ade.domain.SelectionMode
import java.math.BigDecimal
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test

// 비교하는 실험 자체가 맞게 도는지 본다. 어느 방식이 나은지는 확인하지 않는다. 결과는 allocationReport로 본다.
class AllocationSimulatorTest {
    @Test
    @DisplayName("같은 작업 목록이면 결과가 같고, 어느 방식이든 동시 실행 수와 예산을 넘기지 않는다")
    fun repeatsWithinLimits() {
        for (mode: SelectionMode in listOf(SelectionMode.AUTOMATIC, SelectionMode.ORDERED)) {
            val results: List<SimulationResult> = List(2) { AllocationScenario.run(mode, AllocationScenario.RESOURCES.reversed(), AllocationScenario.jobs({ 50 }, seed = 1), workers = 5) }

            val (first, second) = results.map { "${it.finished} ${it.limitHits} ${it.lostQuota} ${it.spentUsd} ${it.medianWaitMinutes}" }
            assertEquals(first, second)
            with(results.first()) {
                assertTrue(finished in 1..50 * 21, "$finished")
                assertFalse(overbooked)
                assertTrue(spentUsd > BigDecimal.ZERO && spentUsd <= BigDecimal(100), "$spentUsd")
            }
        }
    }
}
