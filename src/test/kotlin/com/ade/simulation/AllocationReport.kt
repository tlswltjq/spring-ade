package com.ade.simulation

import com.ade.domain.ResourceSelection
import com.ade.domain.ResourceType
import com.ade.domain.SelectionMode
import com.ade.testAgent
import java.math.BigDecimal
import java.math.RoundingMode
import java.time.Duration
import kotlin.random.Random

// 배분 규칙(AUTOMATIC)을 선착순과 비교한 표를 출력한다. 선착순은 등록한 순서대로 비어 있는 자원을 쓰는 것이고, 실제 코드의 ORDERED로 돌린다.
//   ./gradlew allocationReport
fun main() {
    println("| 하루 작업 | 방식 | 사라진 7일 한도 | 끝낸 작업 | API key로 쓴 금액 | 기다린 시간(중앙값) | 한도에 걸림 |")
    println("|---|---|---|---|---|---|---|")
    val paired: MutableList<String> = mutableListOf()
    for ((load: String, perDay: (Long) -> Int) in AllocationScenario.LOADS) {
        val automatic: MutableList<SimulationResult> = mutableListOf()
        val ordered: MutableMap<String, MutableList<SimulationResult>> = sortedMapOf()
        val differences: MutableMap<String, MutableList<Double>> = sortedMapOf()
        for (seed: Int in 1..SEEDS) {
            val jobs: List<Job> = AllocationScenario.jobs(perDay, seed)
            for (order: List<SimulatedResource> in permutations(AllocationScenario.RESOURCES)) {
                val group: String = groupOf(order)
                val byRule: SimulationResult = AllocationScenario.run(SelectionMode.AUTOMATIC, order, jobs)
                val byOrder: SimulationResult = AllocationScenario.run(SelectionMode.ORDERED, order, jobs)
                automatic += byRule
                ordered.getOrPut(group) { mutableListOf() } += byOrder
                differences.getOrPut(group) { mutableListOf() } += byRule.lostQuota - byOrder.lostQuota
            }
        }
        println(row(load, "맡김", automatic))
        ordered.forEach { (group, results) -> println(row("", "선착순: $group", results)) }
        differences.forEach { (group, values) ->
            paired += "| $load | $group | ${values.count { it < -SAME }} | ${values.count { it in -SAME..SAME }} | ${values.count { it > SAME }} |"
        }
    }
    println()
    println("같은 작업 목록과 등록 순서로 짝지어 본, 사라진 한도. 차이가 한 주 치의 ${(SAME * 100).toInt()}% 안이면 비슷한 것으로 센다.")
    println()
    println("| 하루 작업 | 선착순의 등록 순서 | 맡김이 적음 | 비슷함 | 맡김이 많음 |")
    println("|---|---|---|---|---|")
    paired.forEach { println(it) }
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

    fun run(mode: SelectionMode, resources: List<SimulatedResource>, jobs: List<Job>): SimulationResult {
        val names: List<String> = if (mode == SelectionMode.AUTOMATIC) emptyList() else resources.map { it.name }
        return AllocationSimulator(AGENT.copy(selection = ResourceSelection(mode, names)), resources, jobs, DURATION, workers = 5).run()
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

private fun groupOf(order: List<SimulatedResource>): String {
    val names: List<String> = order.map { it.name }
    if (names.last() != "key") return "API key가 구독보다 앞"
    return if (names.first() == AllocationScenario.SOON) "곧 끝날 구독, 다른 구독, API key" else "다른 구독이 앞, API key가 끝"
}

private fun row(load: String, mode: String, results: List<SimulationResult>): String {
    fun mean(value: (SimulationResult) -> Number): Double = results.map { value(it).toDouble() }.average()
    return "| %s | %s | %.2f | %.1f | %.1f달러 | %.0f분 | %.1f번 |".format(
        load, mode, mean { it.lostQuota }, mean { it.finished }, mean { it.spentUsd }, mean { it.medianWaitMinutes }, mean { it.limitHits },
    )
}

private fun <T> permutations(items: List<T>): List<List<T>> =
    if (items.size <= 1) listOf(items) else items.flatMap { first -> permutations(items - first).map { listOf(first) + it } }
