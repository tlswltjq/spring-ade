package com.ade.domain

import com.ade.ConditionalOnAppMode
import com.ade.storage.DeliveryRepository
import java.time.Clock
import java.time.Duration
import java.time.Instant
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Component

// 받아 둔 webhook이 가리키는 설치를 GitHub의 지금 상태에 맞춘다. 무엇이 왔는지는 보지 않으므로 순서가 바뀌어도 된다.
@Component
@ConditionalOnAppMode
class DeliveryHandler(
    private val deliveryRepository: DeliveryRepository,
    private val installationSynchronizer: InstallationSynchronizer,
    private val clock: Clock,
) {
    private val log: Logger = LoggerFactory.getLogger(javaClass)

    // 같은 설치의 것은 한 번만 읽는다.
    fun handleDue() = deliveryRepository.findDue(Instant.now(clock)).groupBy { it.installationId }.forEach { (installationId, deliveries) ->
        try {
            installationId?.let { installationSynchronizer.synchronize(it) }
            deliveryRepository.markHandled(deliveries.map { it.id }, Instant.now(clock))
        } catch (e: Exception) {
            rethrowIfInterrupted(e)
            log.warn("webhook이 알린 설치를 맞추지 못했다: installation={}, {}", installationId, e.toString())
            deliveries.forEach { delay(it, e) }
        }
    }

    // 기다리는 시간을 두 배씩 늘린다. 끝내 안 되면 그만둔다. 5분마다 모두 맞추는 것이 이어서 한다.
    private fun delay(delivery: Delivery, e: Exception) {
        val attempts: Int = delivery.attempts + 1
        if (attempts >= MAX_ATTEMPTS) return deliveryRepository.markFailed(delivery.id, attempts, Instant.now(clock))
        val wait: Duration = maxOf(FIRST_DELAY.multipliedBy(1L shl delivery.attempts), (e as? GitHubUnavailableException)?.retryAfter ?: Duration.ZERO)
        deliveryRepository.retryLater(delivery.id, attempts, Instant.now(clock).plus(wait))
    }

    companion object {
        private const val MAX_ATTEMPTS = 8
        private val FIRST_DELAY: Duration = Duration.ofSeconds(10)
    }
}
