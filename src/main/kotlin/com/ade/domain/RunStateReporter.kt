package com.ade.domain

import com.ade.storage.RunStateRepository
import java.time.Clock
import java.time.Instant
import org.springframework.stereotype.Component
import org.springframework.transaction.support.TransactionTemplate

// 지금의 상태를 읽어 지표에 보여 준다.
@Component
class RunStateReporter(
    private val runStateRepository: RunStateRepository,
    private val resourceReader: ResourceReader,
    private val runMetrics: RunMetrics,
    private val transactionTemplate: TransactionTemplate,
    private val clock: Clock,
) {
    // 읽지 못하면 앞서 보여 준 값도 치운다. 옛 값이 지금의 값처럼 보이지 않게 한다.
    fun report() {
        val state: RunState = try {
            checkNotNull(transactionTemplate.execute { read() })
        } catch (e: Exception) {
            runMetrics.show(null)
            throw e
        }
        runMetrics.show(state)
    }

    private fun read(): RunState {
        val now: Instant = Instant.now(clock)
        return RunState(RunKind.entries.associateWith { runStateRepository.readQueue(it, now) }, runStateRepository.countPushed(), runStateRepository.countBlocked(), resourceReader.readAll())
    }
}
