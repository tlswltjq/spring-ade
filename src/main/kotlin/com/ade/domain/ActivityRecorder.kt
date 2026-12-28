package com.ade.domain

import com.ade.ConditionalOnWorker
import com.ade.storage.AttemptActivityRepository
import java.time.Clock
import java.time.Duration
import org.springframework.stereotype.Component

// 실행 중인 시도의 agent가 마지막으로 한 일을 적는다. 시도마다 따로 연다.
@Component
@ConditionalOnWorker
class ActivityRecorder(
    private val attemptActivityRepository: AttemptActivityRepository,
    private val secrets: ServerSecrets,
    private val clock: Clock,
) {
    fun open(id: AttemptId): ActivityTrail = ActivityTrail(id, secrets, clock, INTERVAL) { attemptActivityRepository.save(id, it) }

    companion object {
        // 화면은 5초마다 새로 고친다.
        private val INTERVAL: Duration = Duration.ofSeconds(3)
    }
}
