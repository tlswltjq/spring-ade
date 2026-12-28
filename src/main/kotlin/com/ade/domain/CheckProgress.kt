package com.ade.domain

import com.ade.ConditionalOnWorker
import com.ade.storage.CheckProgressRepository
import java.time.Clock
import java.time.Instant
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Component

// 서버가 지금 실행하는 검증. 폴더가 많은 저장소는 다 끝나는 데 10분이 넘게 걸려, 어디까지 했는지 보인다.
class CheckProgress(
    // 몇 번째인지. 1부터 센다.
    val number: Int,
    val total: Int,
    val directory: String,
    val startedAt: Instant,
)

// 검증을 차례로 실행하는 곳(ChangeVerifier, ReviewVerifier, VerificationRunner)이 하나를 시작할 때마다 적고, 모두 끝나면 지운다.
// 적거나 지우지 못해도 검증은 그대로 한다.
@Component
@ConditionalOnWorker
class CheckProgressRecorder(
    private val checkProgressRepository: CheckProgressRepository,
    private val clock: Clock,
) {
    private val log: Logger = LoggerFactory.getLogger(javaClass)

    // index는 runs에서의 자리다.
    fun start(owner: ContainerOwner, runs: List<CheckRun>, index: Int) = attempt(owner) {
        checkProgressRepository.save(owner.containerId, CheckProgress(index + 1, runs.size, runs[index].directory, Instant.now(clock)))
    }

    fun clear(owner: ContainerOwner) = attempt(owner) { checkProgressRepository.delete(owner.containerId) }

    private fun attempt(owner: ContainerOwner, write: () -> Unit) {
        try {
            write()
        } catch (e: Exception) {
            rethrowIfInterrupted(e)
            log.warn("검증이 어디까지 갔는지 적지 못했다. 검증은 계속한다: {}, {}", owner.containerId, e.toString())
        }
    }
}
