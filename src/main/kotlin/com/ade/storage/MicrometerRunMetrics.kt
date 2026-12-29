package com.ade.storage

import com.ade.domain.AgentExecutor
import com.ade.domain.AgentOutcome
import com.ade.domain.AgentResources
import com.ade.domain.FailureCause
import com.ade.domain.FinishedRun
import com.ade.domain.FixKind
import com.ade.domain.FixResult
import com.ade.domain.LastQuota
import com.ade.domain.PullRequestState
import com.ade.domain.QueueState
import com.ade.domain.Recovery
import com.ade.domain.RecoveryMoment
import com.ade.domain.ResourceState
import com.ade.domain.RunKind
import com.ade.domain.RunMetrics
import com.ade.domain.RunState
import com.ade.domain.TaskStatus
import io.micrometer.core.instrument.FunctionCounter
import io.micrometer.core.instrument.MeterRegistry
import io.micrometer.core.instrument.MultiGauge
import io.micrometer.core.instrument.Tags
import io.micrometer.core.instrument.Timer
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Component
import org.springframework.transaction.support.TransactionSynchronization
import org.springframework.transaction.support.TransactionSynchronizationManager

// RunMetrics를 Micrometer로 남긴다. GET /actuator/prometheus로 읽는다. 이름과 뜻은 docs/guide.md의 "지표"에 있다.
// label에는 가짓수가 정해진 값만 쓴다. 작업의 id나 이슈 번호를 쓰면 지표가 끝없이 늘어난다.
@Component
class MicrometerRunMetrics(
    private val registry: MeterRegistry,
    agentResources: AgentResources,
    private val clock: Clock,
) : RunMetrics {
    private val log: Logger = LoggerFactory.getLogger(javaClass)

    private val waiting: MultiGauge = gauge("ade.queue.size", "기다리는 것의 수")
    private val longestWait: MultiGauge = gauge("ade.queue.longest.wait", "가장 오래 기다린 것이 기다린 시간", "seconds")
    private val running: MultiGauge = gauge("ade.running", "실행 중인 것의 수")
    private val blocked: MultiGauge = gauge("ade.tasks.blocked", "먼저 끝나야 할 작업을 기다리는 작업의 수")
    private val pushed: MultiGauge = gauge("ade.tasks.pushed", "push했고 PR은 아직 없는 작업의 수")
    private val resourceRunning: MultiGauge = gauge("ade.resource.running", "자원으로 실행 중인 시도와 분석의 수")
    private val resourceSlots: MultiGauge = gauge("ade.resource.slots", "자원으로 동시에 실행할 수 있는 수")
    private val resourceBudget: MultiGauge = gauge("ade.resource.budget", "자원의 예산", "usd")
    private val resourceCharged: MultiGauge = gauge("ade.resource.charged", "예산에서 뺀 금액", "usd")
    private val resourceReserved: MultiGauge = gauge("ade.resource.reserved", "실행 중인 것이 예약한 금액", "usd")
    private val resourceUtilization: MultiGauge = gauge("ade.resource.utilization", "마지막으로 읽은 한도의 사용률. 1이면 다 썼다")
    private val recoveredAtStartup: MultiGauge = gauge("ade.startup.recovered", "이번에 서버를 켤 때 정리한 끊긴 작업의 수")

    // 끊긴 시도와 분석의 수. DB에서 처음 읽은 뒤에 등록한다. 0부터 보이면 서버를 켤 때마다 그만큼 새로 끊긴 것으로 세게 된다.
    private val interrupted = ConcurrentHashMap<RunKind, Long>()

    // Prometheus는 처음 나타난 값을 늘어난 것으로 세지 않는다. 첫 번째 일도 세어지게 0인 값을 미리 만든다.
    init {
        RunKind.entries.forEach { wait(it) }
        listOf(true, false).forEach { search(it) }
        agentResources.all.forEach { resource ->
            AgentOutcome.entries.forEach { duration(RunKind.TASK, resource.name, it) }
            if (resource.type in AgentExecutor.SPRING_AI.resourceTypes) {
                listOf(AgentOutcome.SUCCEEDED, AgentOutcome.FAILED, AgentOutcome.CANCELED).forEach { duration(RunKind.ANALYSIS, resource.name, it) }
            }
        }
        listOf(TaskStatus.PR_OPENED, TaskStatus.NO_CHANGES, TaskStatus.CANCELED).forEach { ended(it, null) }
        FailureCause.entries.forEach { ended(TaskStatus.FAILED, it) }
        listOf(PullRequestState.MERGED, PullRequestState.CLOSED).forEach { state -> listOf(true, false).forEach { pullRequest(state, it) } }
        FixKind.entries.forEach { kind -> FixResult.entries.forEach { fix(kind, it) } }
        results(Recovery(0, 0, 0)).keys.forEach { abandoned(it) }
    }

    override fun started(kind: RunKind, waited: Duration) = afterCommit { wait(kind).record(maxOf(waited, Duration.ZERO)) }

    override fun searched(took: Duration, found: Boolean) = afterCommit { search(found).record(took) }

    override fun finished(run: FinishedRun) = afterCommit {
        duration(run.kind, run.resource.name, run.outcome).record(run.took)
        for (usage in run.usage?.models.orEmpty()) {
            val tags: Tags = Tags.of("resource", run.resource.name, "model", usage.model)
            mapOf("input" to usage.inputTokens, "output" to usage.outputTokens, "cache_read" to usage.cacheReadTokens, "cache_write" to usage.cacheWriteTokens)
                .forEach { (type, tokens) -> registry.counter("ade.tokens", tags.and("type", type)).increment(tokens.toDouble()) }
        }
    }

    override fun taskEnded(status: TaskStatus, failure: FailureCause?) = afterCommit { ended(status, failure).increment() }

    override fun pullRequestEnded(state: PullRequestState, took: Duration, helped: Boolean) =
        afterCommit { pullRequest(state, helped).record(maxOf(took, Duration.ZERO)) }

    override fun fixFinished(kind: FixKind, result: FixResult) = afterCommit { fix(kind, result).increment() }

    override fun recovered(moment: RecoveryMoment, recovery: Recovery) = afterCommit {
        when (moment) {
            // 서버를 켤 때마다 0부터 다시 세는 값이라, 켜면서 센 것은 늘어난 것으로 보이지 않는다. 그대로 보여 준다.
            RecoveryMoment.STARTUP -> recoveredAtStartup.show(results(recovery).map { (result, count) -> row(count, "result", result) })
            RecoveryMoment.RUNNING -> results(recovery).forEach { (result, count) -> abandoned(result).increment(count.toDouble()) }
        }
    }

    override fun show(state: RunState?) = afterCommit {
        val queues: Map<RunKind, QueueState> = state?.queues.orEmpty()
        waiting.show(queues.map { (kind, queue) -> row(queue.waiting, "kind", label(kind)) })
        longestWait.show(queues.map { (kind, queue) -> row(queue.longestWait.toMillis() / 1000.0, "kind", label(kind)) })
        running.show(queues.map { (kind, queue) -> row(queue.running, "kind", label(kind)) })
        blocked.show(listOfNotNull(state?.let { row(it.blocked) }))
        pushed.show(listOfNotNull(state?.let { row(it.pushed) }))
        queues.forEach { (kind, queue) -> showInterrupted(kind, queue.interrupted) }

        val resources: List<ResourceState> = state?.resources.orEmpty()
        resourceRunning.show(resources.map { row(it.usage.running, "resource", it.resource.name) })
        resourceSlots.show(resources.map { row(it.resource.concurrency, "resource", it.resource.name) })
        val budgeted: List<ResourceState> = resources.filter { it.resource.budgetUsd != null }
        resourceBudget.show(budgeted.map { row(checkNotNull(it.resource.budgetUsd), "resource", it.resource.name) })
        resourceCharged.show(budgeted.map { row(it.usage.chargedUsd, "resource", it.resource.name) })
        resourceReserved.show(budgeted.map { row(it.usage.reservedUsd, "resource", it.resource.name) })
        // 이미 초기화된 한도의 사용률은 지금의 값이 아니다.
        val now: Instant = Instant.now(clock)
        resourceUtilization.show(
            resources.flatMap { state ->
                state.quotas.filter { it.expectedReset > now }.mapNotNull { quota: LastQuota ->
                    quota.quota.lastUtilization?.let { row(it, "resource", state.resource.name, "window", quota.quota.window) }
                }
            },
        )
    }

    private fun showInterrupted(kind: RunKind, count: Long) {
        if (interrupted.put(kind, count) == null) {
            FunctionCounter.builder("ade.runs.interrupted", interrupted) { it.getValue(kind).toDouble() }.tag("kind", label(kind))
                .description("지금까지 끊긴 시도와 분석의 수").register(registry)
        }
    }

    private fun wait(kind: RunKind): Timer = Timer.builder("ade.queue.wait").tag("kind", label(kind)).description("꺼낼 때까지 기다린 시간")
        .serviceLevelObjectives(*WAITS).register(registry)

    private fun search(found: Boolean): Timer = Timer.builder("ade.queue.search").tag("found", "$found").description("실행할 작업을 한 번 찾는 데 걸린 시간")
        .serviceLevelObjectives(*SEARCHES).register(registry)

    private fun duration(kind: RunKind, resource: String, outcome: AgentOutcome): Timer = Timer.builder("ade.runs")
        .tags("kind", label(kind), "resource", resource, "outcome", outcome.name).description("끝난 시도와 분석이 걸린 시간")
        .serviceLevelObjectives(*RUNS).register(registry)

    private fun ended(status: TaskStatus, failure: FailureCause?) = registry.counter("ade.tasks.ended", "status", status.name, "cause", failure?.name ?: "NONE")

    private fun pullRequest(state: PullRequestState, helped: Boolean): Timer = Timer.builder("ade.pull.requests")
        .tags("state", state.name, "helped", "$helped").description("연 PR이 병합되거나 닫힐 때까지 걸린 시간").serviceLevelObjectives(*WAITS).register(registry)

    private fun fix(kind: FixKind, result: FixResult) = registry.counter("ade.fixes", "kind", kind.name, "result", result.name)

    private fun abandoned(result: String) = registry.counter("ade.tasks.abandoned", "result", result)

    private fun results(recovery: Recovery): Map<String, Int> =
        mapOf("requeued" to recovery.resumed, "failed" to recovery.failed, "canceled" to recovery.canceled)

    private fun label(kind: RunKind): String = kind.name.lowercase()

    private fun gauge(name: String, description: String, unit: String? = null): MultiGauge =
        MultiGauge.builder(name).description(description).baseUnit(unit).register(registry)

    private fun row(value: Number, vararg tags: String): MultiGauge.Row<Number> = MultiGauge.Row.of(Tags.of(*tags), value)

    private fun MultiGauge.show(rows: List<MultiGauge.Row<Number>>) = register(rows, true)

    private fun afterCommit(record: () -> Unit) {
        if (!TransactionSynchronizationManager.isSynchronizationActive()) return safely(record)
        TransactionSynchronizationManager.registerSynchronization(object : TransactionSynchronization {
            override fun afterCommit() = safely(record)
        })
    }

    // 지표를 남기지 못했다고 작업을 실패시키지 않는다.
    private fun safely(record: () -> Unit) {
        try {
            record()
        } catch (e: Exception) {
            log.warn("지표를 남기지 못했다", e)
        }
    }

    companion object {
        private val SEARCHES: Array<Duration> = arrayOf<Long>(5, 10, 25, 50, 100, 250, 500, 1000, 5000).map { Duration.ofMillis(it) }.toTypedArray()
        private val WAITS: Array<Duration> = arrayOf<Long>(1, 10, 60, 600, 3600, 6 * 3600, 24 * 3600).map { Duration.ofSeconds(it) }.toTypedArray()
        private val RUNS: Array<Duration> = arrayOf<Long>(1, 5, 10, 20, 30, 60, 120).map { Duration.ofMinutes(it) }.toTypedArray()
    }
}
