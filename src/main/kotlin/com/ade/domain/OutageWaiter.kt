package com.ade.domain

import com.ade.storage.isDatabaseOutage
import java.time.Duration
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Component
import org.springframework.transaction.support.TransactionTemplate

// GitHub나 DB, 라이브러리를 받는 곳에 잠시 닿지 않으면 기다렸다가 다시 한다. 그동안 작업이 하나씩 실패로 끝나거나, 끝난 agent의 결과를 잃지 않게 한다.
// 다른 실패는 기다려도 같으므로 바로 던진다.
@Component
class OutageWaiter(
    private val policy: RecoveryPolicy,
    private val transactionTemplate: TransactionTemplate,
) {
    private val log: Logger = LoggerFactory.getLogger(javaClass)

    // action은 여러 번 해도 결과가 같아야 한다. 너무 오래 닿지 않거나(RecoveryPolicy.outageLimit) 기다리는 중에 취소를 받으면 마지막 실패를 던진다.
    // 서버가 멈추는 중이면 InterruptedException이다.
    fun <T> run(isCanceled: () -> Boolean = { false }, action: () -> T): T {
        val startedAt: Long = System.nanoTime()
        var delay: Duration = FIRST_DELAY
        while (true) {
            val outage: Exception = try {
                return action()
            } catch (e: Exception) {
                rethrowIfInterrupted(e)
                if (e !is GitHubUnavailableException && e !is DownloadUnavailableException && !isDatabaseOutage(e)) throw e
                e
            }
            val wait: Duration = maxOf(delay, (outage as? GitHubUnavailableException)?.retryAfter ?: Duration.ZERO)
            // 하다가 실패하기까지 걸린 시간도 센다. DB는 한 번에 30초쯤 걸린다.
            if (Duration.ofNanos(System.nanoTime() - startedAt) + wait > policy.outageLimit) throw outage
            // 오래 이어지면 되풀이된다. stack trace는 끝내 하지 못했을 때 부르는 쪽이 남긴다.
            log.warn("밖에 닿지 않는다. {}초 뒤에 다시 한다: {}", wait.toSeconds(), outage.message)
            if (!sleep(wait, isCanceled)) throw outage
            delay = minOf(delay.multipliedBy(2), MAX_DELAY)
        }
    }

    // 결과를 한 트랜잭션에 저장한다. 커밋한 뒤 답을 받지 못했을 수 있으므로, 다시 할 때는 isSaved로 이미 저장됐는지 먼저 본다.
    fun save(isSaved: () -> Boolean, save: () -> Unit) {
        var isRetry = false
        run {
            val retry: Boolean = isRetry
            isRetry = true
            transactionTemplate.executeWithoutResult { if (!retry || !isSaved()) save() }
        }
    }

    // 다 기다렸으면 true, 취소를 받았으면 false다.
    private fun sleep(wait: Duration, isCanceled: () -> Boolean): Boolean {
        val end: Long = System.nanoTime() + wait.toNanos()
        while (System.nanoTime() < end) {
            if (isCanceled()) return false
            Thread.sleep(minOf(CANCEL_CHECK, Duration.ofNanos(maxOf(end - System.nanoTime(), 0))))
        }
        return !isCanceled()
    }

    companion object {
        private val FIRST_DELAY: Duration = Duration.ofSeconds(1)
        private val MAX_DELAY: Duration = Duration.ofMinutes(1)
        private val CANCEL_CHECK: Duration = Duration.ofSeconds(1)
    }
}
