package com.ade.simulation

import com.ade.domain.AgentProfile
import com.ade.domain.AgentResource
import com.ade.domain.BillingType
import com.ade.domain.LastLimit
import com.ade.domain.LastQuota
import com.ade.domain.QuotaUsage
import com.ade.domain.ResourceChoice
import com.ade.domain.ResourceChooser
import com.ade.domain.ResourceState
import com.ade.domain.ResourceType
import com.ade.domain.ResourceUsage
import java.math.BigDecimal
import java.time.Duration
import java.time.Instant

// 작업 목록 하나를 자원들로 실행하면 어떻게 되는지 1분씩 시간을 빨리 감아 본다. 자원은 서버가 쓰는 ResourceChooser가 고른다.
// 자원의 상태도 서버가 아는 만큼만 준다. 한도의 사용률은 끝난 실행에서 마지막으로 읽은 값이다.
class AllocationSimulator(
    private val agent: AgentProfile,
    // 등록한 순서다.
    resources: List<SimulatedResource>,
    private val jobs: List<Job>,
    private val duration: Duration,
    private val workers: Int,
) {
    private val chooser = ResourceChooser()
    private val resources: List<ResourceRun> = resources.map { ResourceRun(it) }
    private val running: MutableList<JobRun> = mutableListOf()
    private val queue: MutableList<Job> = mutableListOf()
    // 작업마다, 끝까지 간 실행을 시작할 때까지 기다린 시간(분).
    private val waits: MutableMap<Job, Long> = mutableMapOf()
    private var finished = 0
    private var limitHits = 0
    private var overbooked = false

    fun run(): SimulationResult {
        val arrivals: ArrayDeque<Job> = ArrayDeque(jobs.sortedBy { it.arrivesAt })
        // 이때가 되거나 무언가 바뀌기 전에는 다시 골라도 결과가 같다.
        var retryAt = 0L
        for (minute: Long in 0 until duration.toMinutes()) {
            resources.forEach { it.passTo(minute) }
            var changed: Boolean = advanceRuns(minute)
            while (arrivals.isNotEmpty() && arrivals.first().arrivesAt <= minute) {
                queue += arrivals.removeFirst()
                changed = true
            }
            if (changed || minute >= retryAt) retryAt = startJobs(minute)
        }
        resources.forEach { it.passTo(duration.toMinutes()) }
        return SimulationResult(
            finished = finished,
            limitHits = limitHits,
            lostQuota = resources.sumOf { it.lostQuota },
            remainingQuota = resources.sumOf { it.remainingQuota },
            spentUsd = resources.sumOf { it.spentUsd },
            medianWaitMinutes = jobs.map { waits[it] ?: (duration.toMinutes() - it.arrivesAt) }.sorted()[jobs.size / 2],
            overbooked = overbooked,
        )
    }

    // 실행 중인 작업을 1분 진행한다. 끝난 것이 있으면 true다.
    private fun advanceRuns(minute: Long): Boolean {
        val ended: List<JobRun> = running.filter { run ->
            if (!run.resource.use(run.job.quotaShare / run.job.minutes, minute)) {
                // 한도에 걸렸다. 처음부터 다시 실행한다.
                limitHits++
                run.resource.hitLimit(minute)
                queue += run.job
                queue.sortBy { it.arrivesAt }
                true
            } else if (minute - run.startedAt >= run.job.minutes) {
                finished++
                waits[run.job] = run.startedAt - run.job.arrivesAt
                run.resource.charge(run.job)
                true
            } else {
                false
            }
        }
        running -= ended.toSet()
        ended.forEach { it.resource.readQuotas(minute) }
        return ended.isNotEmpty()
    }

    // 오래 기다린 작업부터 시작한다. 자원이 모자라면 다시 골라 볼 시각을 돌려준다.
    private fun startJobs(minute: Long): Long {
        while (queue.isNotEmpty() && running.size < workers) {
            val choice: ResourceChoice = chooser.choose(agent, resources.map { stateOf(it) }, instant(minute))
            val chosen: AgentResource = choice.resource ?: return choice.unavailable.mapNotNull { it.until }.minOfOrNull { minuteOf(it) } ?: Long.MAX_VALUE
            running += JobRun(queue.removeFirst(), resources.first { it.resource === chosen }, minute)
            overbooked = overbooked || running.groupingBy { it.resource }.eachCount().any { (run, count) -> count > run.resource.concurrency }
        }
        return Long.MAX_VALUE
    }

    // 서버가 DB에서 읽는 것과 같은 값.
    private fun stateOf(run: ResourceRun): ResourceState {
        val count: Int = running.count { it.resource === run }
        val reserved: BigDecimal = run.resource.reservationFor(agent)?.multiply(count.toBigDecimal()) ?: BigDecimal.ZERO
        return ResourceState(run.resource, ResourceUsage(count, reserved, run.spentUsd), run.lastQuotas, run.lastLimit)
    }

    private class JobRun(
        val job: Job,
        val resource: ResourceRun,
        val startedAt: Long,
    )
}

// 작업 하나. 시각과 시간은 실험을 시작한 때부터 센 분이다.
class Job(
    val arrivesAt: Long,
    val minutes: Long,
    // 구독으로 실행하면 쓰는 5시간 한도의 비율.
    val quotaShare: Double,
    // API key로 실행하면 드는 금액.
    val costUsd: BigDecimal,
)

class SimulatedResource(
    val name: String,
    val type: ResourceType,
    val concurrency: Int = 1,
    // 쓸 수 있는 기간이 끝나는 시각.
    val expiresAt: Duration? = null,
    val budgetUsd: BigDecimal? = null,
    // 7일 한도가 처음으로 초기화되는 시각.
    val firstWeeklyReset: Duration = WEEK,
)

class SimulationResult(
    val finished: Int,
    val limitHits: Int,
    // 초기화되거나 기간이 끝날 때 남아 있던 7일 한도의 합. 1이면 구독 하나의 한 주 치다.
    val lostQuota: Double,
    // 실험이 끝날 때 아직 초기화되지 않고 남아 있던 7일 한도의 합. 이만큼은 사라진 것도 쓴 것도 아니다.
    val remainingQuota: Double,
    val spentUsd: BigDecimal,
    // 끝내지 못한 작업은 실험이 끝날 때까지 기다린 것으로 센다.
    val medianWaitMinutes: Long,
    // 어느 자원에서든 동시 실행 수를 넘긴 적이 있는지.
    val overbooked: Boolean,
)

private class ResourceRun(simulated: SimulatedResource) {
    val resource = AgentResource(simulated.name, simulated.type, simulated.concurrency, simulated.expiresAt?.let { instant(it.toMinutes()) }, simulated.budgetUsd)
    private val expiresAt: Long = simulated.expiresAt?.toMinutes() ?: Long.MAX_VALUE
    private val windows: List<Window> =
        if (simulated.type.billing == BillingType.SUBSCRIPTION) {
            listOf(Window("five_hour", FIVE_HOURS, resetsAt = null), Window("seven_day", WEEK, resetsAt = simulated.firstWeeklyReset.toMinutes()))
        } else {
            emptyList()
        }
    private var expired = false

    var lostQuota = 0.0
        private set
    val remainingQuota: Double get() = windows.lastOrNull()?.takeUnless { expired }?.let { 1 - it.used } ?: 0.0
    var spentUsd: BigDecimal = BigDecimal.ZERO
        private set
    var lastQuotas: List<LastQuota> = emptyList()
        private set
    var lastLimit: LastLimit? = null
        private set

    // 5시간 한도는 처음 쓸 때 열리므로, 쓰지 않으면 남는 것도 없다. 사라진 몫은 7일 한도로만 센다.
    fun passTo(minute: Long) {
        if (expired) return
        val weekly: Window = windows.lastOrNull() ?: return
        if (minute >= expiresAt) {
            expired = true
            lostQuota += 1 - weekly.used
            return
        }
        if (minute >= checkNotNull(weekly.resetsAt)) lostQuota += 1 - weekly.used
        windows.forEach { it.passTo(minute) }
    }

    // 한도에 걸리면 false다.
    fun use(share: Double, minute: Long): Boolean = windows.map { it.use(share, minute) }.all { it }

    fun hitLimit(minute: Long) {
        lastLimit = LastLimit(instant(minute), windows.filter { it.used >= 1.0 }.mapNotNull { it.resetsAt }.maxOrNull()?.let { instant(it) })
    }

    fun charge(job: Job) {
        if (resource.budgetUsd != null) spentUsd += job.costUsd
    }

    fun readQuotas(minute: Long) {
        lastQuotas = windows.map { window ->
            LastQuota(QuotaUsage(window.name, null, window.used.toBigDecimal(), "allowed", window.resetsAt?.let { instant(it) }), instant(minute))
        }
    }

    private class Window(
        val name: String,
        private val length: Duration,
        // 5시간 한도는 처음 쓸 때 정해진다.
        var resetsAt: Long?,
    ) {
        private val periodic: Boolean = resetsAt != null
        var used = 0.0
            private set

        fun passTo(minute: Long) {
            val reset: Long = resetsAt ?: return
            if (minute < reset) return
            used = 0.0
            resetsAt = if (periodic) reset + length.toMinutes() else null
        }

        fun use(share: Double, minute: Long): Boolean {
            if (resetsAt == null) resetsAt = minute + length.toMinutes()
            // 7일 한도는 5시간 한도의 8배로 본다.
            used = minOf(1.0, used + if (periodic) share / WEEKLY_RATIO else share)
            return used < 1.0
        }
    }

    companion object {
        private const val WEEKLY_RATIO = 8
    }
}

val WEEK: Duration = Duration.ofDays(7)
private val FIVE_HOURS: Duration = Duration.ofHours(5)
private val START: Instant = Instant.parse("2026-01-01T00:00:00Z")

private fun instant(minute: Long): Instant = START.plus(Duration.ofMinutes(minute))

private fun minuteOf(instant: Instant): Long = Duration.between(START, instant).toMinutes()
