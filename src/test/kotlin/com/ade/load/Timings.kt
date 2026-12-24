package com.ade.load

import com.ade.domain.RunMetrics
import com.ade.storage.MicrometerRunMetrics
import java.time.Duration
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.math.ceil
import kotlin.time.TimedValue
import kotlin.time.measureTimedValue
import kotlin.time.toJavaDuration
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Primary

// 잰 시간을 모두 모은다.
class Timings(
    private val times: MutableList<Duration> = CopyOnWriteArrayList(),
) {
    fun <T> time(action: () -> T): T {
        val timed: TimedValue<T> = measureTimedValue(action)
        times += timed.duration.toJavaDuration()
        return timed.value
    }

    override fun toString(): String {
        val sorted: List<Duration> = times.sorted()
        if (sorted.isEmpty()) return "-"
        return listOf(sorted[sorted.size / 2], sorted[ceil(sorted.size * 0.95).toInt() - 1], sorted.last()).joinToString(" / ") { "%.0f".format(it.toNanos() / 1e6) }
    }
}

// worker가 작업을 찾는 데 걸린 시간을 지표와 함께 모은다. 지표의 분포는 구간으로만 남아 p95를 정확히 알 수 없다.
class SearchTimes(
    private val metrics: MicrometerRunMetrics,
) : RunMetrics by metrics {
    private val searches: MutableList<Pair<Duration, Boolean>> = CopyOnWriteArrayList()

    override fun searched(took: Duration, found: Boolean) {
        searches += took to found
        metrics.searched(took, found)
    }

    fun clear() = searches.clear()

    fun found() = Timings(searches.filter { it.second }.map { it.first }.toMutableList())

    fun notFound() = Timings(searches.filterNot { it.second }.map { it.first }.toMutableList())
}

@TestConfiguration(proxyBeanMethods = false)
class SearchTimesConfiguration {
    @Bean
    @Primary
    fun searchTimes(metrics: MicrometerRunMetrics): SearchTimes = SearchTimes(metrics)
}
