package com.ade.simulation

import com.ade.domain.ResourceSelection
import com.ade.domain.ResourceType
import com.ade.domain.SelectionMode
import com.ade.testAgent
import java.math.BigDecimal
import java.math.RoundingMode
import java.time.Duration
import kotlin.math.abs
import kotlin.random.Random

// 배분 규칙(AUTOMATIC)을 선착순과 비교한 표를 출력한다. 선착순은 등록한 순서대로 비어 있는 자원을 쓰는 것이고, 실제 코드의 ORDERED로 돌린다.
//   ./gradlew allocationReport
fun main() {
    val comparisons: List<Comparison> = AllocationScenario.WORKERS.flatMap { workers -> AllocationScenario.LOADS.map { (load, perDay) -> compare(workers, load, perDay) } }
    println("| 함께 실행 | 하루 작업 | 방식 | 사라진 한도 | 끝날 때 남은 한도 | 끝낸 작업 | API key로 쓴 금액 | 기다린 시간(중앙값) | 한도에 걸림 |")
    println("|---|---|---|---|---|---|---|---|---|")
    for (comparison: Comparison in comparisons) {
        println(row("${comparison.workers}개 | ${comparison.load}", "맡김", comparison.pairs.map { it.byRule }))
        comparison.groups.forEach { (group, pairs) -> println(row("| ", "선착순: $group", pairs.map { it.byOrder })) }
    }
    println()
    println("같은 작업 목록과 등록 순서로 짝지어, 맡김이 나은 번수 / 비슷한 번수 / 나쁜 번수. 사라진 한도는 차이가 한 주 치의 ${(SAME * 100).toInt()}% 안이면, 끝낸 작업은 수가 같으면 비슷한 것으로 센다.")
    println()
    println("| 함께 실행 | 하루 작업 | 선착순의 등록 순서 | 사라진 한도 | 끝낸 작업 |")
    println("|---|---|---|---|---|")
    for (comparison: Comparison in comparisons) {
        for ((group: String, pairs: List<Pair>) in comparison.groups) {
            val lost: String = count(pairs) { (it.byOrder.lostQuota - it.byRule.lostQuota).takeUnless { saved -> abs(saved) <= SAME } ?: 0.0 }
            val finished: String = count(pairs) { (it.byRule.finished - it.byOrder.finished).toDouble() }
            println("| ${comparison.workers}개 | ${comparison.load} | $group | $lost | $finished |")
        }
    }
}

object AllocationScenario {
    private val DURATION: Duration = Duration.ofDays(21)
    private val AGENT = testAgent(timeLimit = Duration.ofHours(1))
    const val SOON = "sub-ending"

    // 지금은 같은 회사의 구독을 하나만 등록할 수 있다. 여기의 구독 셋은 회사가 서로 다른 것을 뜻한다.
    val RESOURCES: List<SimulatedResource> = listOf(
        // 6일 뒤에 기간이 끝난다. 7일 한도는 그 전에 한 번 초기화된다.
        SimulatedResource(SOON, ResourceType.CLAUDE_SUBSCRIPTION, expiresAt = Duration.ofDays(6), firstWeeklyReset = Duration.ofDays(3)),
        SimulatedResource("sub-early", ResourceType.CLAUDE_SUBSCRIPTION, firstWeeklyReset = Duration.ofDays(2)),
        SimulatedResource("sub-late", ResourceType.CLAUDE_SUBSCRIPTION, firstWeeklyReset = Duration.ofDays(5)),
        SimulatedResource("key", ResourceType.ANTHROPIC_API_KEY, concurrency = 2, budgetUsd = BigDecimal(100)),
    )

    // 날마다 오는 작업의 수.
    val LOADS: Map<String, (Long) -> Int> = mapOf(
        "한가함(8개)" to { 8 },
        "보통(25개)" to { 25 },
        "넘침(50개)" to { 50 },
        "들쭉날쭉(사흘은 5개, 나흘은 50개)" to { day -> if (day % 7 < 3) 5 else 50 },
    )

    // 서버가 함께 실행하는 작업의 수. 서버의 기본값(ade.worker.concurrency)과, 자원의 자리를 모두 더한 수다.
    val WORKERS: List<Int> = listOf(1, RESOURCES.sumOf { it.concurrency })

    fun run(mode: SelectionMode, resources: List<SimulatedResource>, jobs: List<Job>, workers: Int): SimulationResult {
        val names: List<String> = if (mode == SelectionMode.AUTOMATIC) emptyList() else resources.map { it.name }
        return AllocationSimulator(AGENT.copy(selection = ResourceSelection(mode, names)), resources, jobs, DURATION, workers).run()
    }

    // 날마다 9시부터 18시 사이에 온다. 하나가 5시간 한도의 4~16%를 쓰고 10~50분 걸린다. API key로 실행하면 1~5달러다.
    fun jobs(perDay: (Long) -> Int, seed: Int): List<Job> {
        val random = Random(seed)
        return (0 until DURATION.toDays()).flatMap { day ->
            List(perDay(day)) {
                val size: Double = random.nextDouble()
                Job(
                    arrivesAt = day * 24 * 60 + random.nextLong(9 * 60, 18 * 60),
                    minutes = 10 + (size * 40).toLong(),
                    quotaShare = 0.04 + size * 0.12,
                    costUsd = BigDecimal(1 + size * 4).setScale(2, RoundingMode.HALF_UP),
                )
            }
        }
    }
}

private const val SEEDS = 20
private const val SAME = 0.05

// 같은 작업 목록과 등록 순서를 두 방식으로 실행한 결과.
private class Pair(
    val group: String,
    val byRule: SimulationResult,
    val byOrder: SimulationResult,
)

private class Comparison(
    val workers: Int,
    val load: String,
    val pairs: List<Pair>,
) {
    val groups: Map<String, List<Pair>> = pairs.groupBy { it.group }.toSortedMap()
}

private fun compare(workers: Int, load: String, perDay: (Long) -> Int): Comparison {
    val pairs: List<Pair> = (1..SEEDS).toList().parallelStream().map { seed ->
        val jobs: List<Job> = AllocationScenario.jobs(perDay, seed)
        permutations(AllocationScenario.RESOURCES).map { order ->
            Pair(
                groupOf(order),
                byRule = AllocationScenario.run(SelectionMode.AUTOMATIC, order, jobs, workers),
                byOrder = AllocationScenario.run(SelectionMode.ORDERED, order, jobs, workers),
            )
        }
    }.toList().flatten()
    return Comparison(workers, load, pairs)
}

private fun groupOf(order: List<SimulatedResource>): String {
    val names: List<String> = order.map { it.name }
    if (names.last() != "key") return "API key가 구독보다 앞"
    return if (names.first() == AllocationScenario.SOON) "곧 끝날 구독, 다른 구독, API key" else "다른 구독이 앞, API key가 끝"
}

// gain은 맡김이 나으면 0보다 크고, 비슷하면 0이다.
private fun count(pairs: List<Pair>, gain: (Pair) -> Double): String = pairs.map(gain).let { gains ->
    "${gains.count { it > 0 }} / ${gains.count { it == 0.0 }} / ${gains.count { it < 0 }}"
}

private fun row(load: String, mode: String, results: List<SimulationResult>): String {
    fun mean(value: (SimulationResult) -> Number): Double = results.map { value(it).toDouble() }.average()
    return "| %s | %s | %.2f | %.2f | %.1f | %.1f달러 | %.0f분 | %.1f번 |".format(
        load, mode, mean { it.lostQuota }, mean { it.remainingQuota }, mean { it.finished }, mean { it.spentUsd }, mean { it.medianWaitMinutes }, mean { it.limitHits },
    )
}

private fun <T> permutations(items: List<T>): List<List<T>> =
    if (items.size <= 1) listOf(items) else items.flatMap { first -> permutations(items - first).map { listOf(first) + it } }
