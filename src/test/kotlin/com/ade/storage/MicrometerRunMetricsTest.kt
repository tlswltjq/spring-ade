package com.ade.storage

import com.ade.domain.AgentResources
import com.ade.domain.FailureCause
import com.ade.domain.LastQuota
import com.ade.domain.QueueState
import com.ade.domain.QuotaUsage
import com.ade.domain.ResourceState
import com.ade.domain.ResourceUsage
import com.ade.domain.RunKind
import com.ade.domain.RunState
import com.ade.domain.TaskStatus
import com.ade.testResource
import io.micrometer.core.instrument.Meter
import io.micrometer.core.instrument.MeterRegistry
import io.micrometer.core.instrument.config.MeterFilter
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import java.math.BigDecimal
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.springframework.transaction.support.TransactionSynchronization
import org.springframework.transaction.support.TransactionSynchronizationManager

class MicrometerRunMetricsTest {
    private val now: Instant = Instant.parse("2026-01-01T00:00:00Z")
    private val resource = testResource()
    private val registry = SimpleMeterRegistry()
    private val metrics = createMetrics(registry)

    @Test
    @DisplayName("트랜잭션이 저장된 뒤에 세고, 되돌려지면 세지 않는다")
    fun countsAfterCommit() {
        inTransaction(commit = false) { metrics.taskEnded(TaskStatus.FAILED, FailureCause.AGENT) }
        assertEquals(0.0, failures())

        inTransaction(commit = true) {
            metrics.taskEnded(TaskStatus.FAILED, FailureCause.AGENT)
            assertEquals(0.0, failures())
        }
        assertEquals(1.0, failures())

        metrics.taskEnded(TaskStatus.FAILED, FailureCause.AGENT)
        assertEquals(2.0, failures())
    }

    @Test
    @DisplayName("지표를 남기지 못해도 예외를 던지지 않는다")
    fun survivesFailure() {
        val broken = SimpleMeterRegistry()
        val metrics: MicrometerRunMetrics = createMetrics(broken)
        broken.clear()
        broken.config().meterFilter(object : MeterFilter {
            override fun map(id: Meter.Id): Meter.Id = error("지표를 만들 수 없다")
        })

        metrics.taskEnded(TaskStatus.PR_OPENED, null)
        inTransaction(commit = true) { metrics.taskEnded(TaskStatus.PR_OPENED, null) }
    }

    @Test
    @DisplayName("상태를 읽지 못하면 앞의 값을 치운다. 끊긴 수는 처음 읽은 뒤부터 보이고 치우지 않는다")
    fun hidesUnknownState() {
        assertNull(registry.find("ade.queue.size").gauge())
        assertNull(registry.find("ade.runs.interrupted").functionCounter())

        metrics.show(state(waiting = 3, interrupted = 7))
        assertEquals(3.0, registry.get("ade.queue.size").tag("kind", "task").gauge().value())
        assertEquals(7.0, registry.get("ade.runs.interrupted").tag("kind", "task").functionCounter().count())

        metrics.show(null)
        assertNull(registry.find("ade.queue.size").gauge())
        assertNull(registry.find("ade.resource.running").gauge())
        assertEquals(7.0, registry.get("ade.runs.interrupted").tag("kind", "task").functionCounter().count())

        metrics.show(state(waiting = 1, interrupted = 8))
        assertEquals(1.0, registry.get("ade.queue.size").tag("kind", "task").gauge().value())
        assertEquals(8.0, registry.get("ade.runs.interrupted").tag("kind", "task").functionCounter().count())
    }

    @Test
    @DisplayName("한도의 사용률은 아직 초기화되지 않은 것만 보여 준다")
    fun hidesResetQuota() {
        fun quota(window: String, resetsAt: Instant) = LastQuota(QuotaUsage(window, null, BigDecimal("0.4"), "allowed", resetsAt), readAt = now.minusSeconds(60))

        metrics.show(state(quotas = listOf(quota("five_hour", now), quota("seven_day", now.plusSeconds(1)))))

        assertEquals(listOf("seven_day" to 0.4), registry.get("ade.resource.utilization").gauges().map { it.id.getTag("window") to it.value() })
    }

    private fun createMetrics(registry: MeterRegistry) = MicrometerRunMetrics(registry, AgentResources(listOf(resource)), Clock.fixed(now, ZoneOffset.UTC))

    private fun failures(): Double = registry.get("ade.tasks.ended").tags("status", "FAILED", "cause", "AGENT").counter().count()

    private fun state(waiting: Int = 0, interrupted: Long = 0, quotas: List<LastQuota> = emptyList()) = RunState(
        mapOf(RunKind.TASK to QueueState(waiting, Duration.ZERO, running = 0, interrupted)),
        pushed = 0,
        blocked = 0,
        listOf(ResourceState(resource, ResourceUsage(0, BigDecimal.ZERO, BigDecimal.ZERO), quotas)),
    )

    private fun inTransaction(commit: Boolean, action: () -> Unit) {
        TransactionSynchronizationManager.initSynchronization()
        try {
            action()
            if (commit) TransactionSynchronizationManager.getSynchronizations().forEach(TransactionSynchronization::afterCommit)
        } finally {
            TransactionSynchronizationManager.clearSynchronization()
        }
    }
}
