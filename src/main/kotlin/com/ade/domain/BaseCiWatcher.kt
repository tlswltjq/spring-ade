package com.ade.domain

import com.ade.ConditionalOnWorker
import com.ade.storage.BaseCiRepository
import java.time.Clock
import java.time.Duration
import java.time.Instant
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Component

// 사람이 병합한 commit의 CI를 본다. 실패한 것은 누가 병합했든 기준 branch가 다시 통과할 때까지 본다.
// 적기만 한다. 자동 병합을 멈추거나 되돌리는 PR을 여는 것은 스스로 병합한 것을 보는 MergeWatcher만 한다.
@Component
@ConditionalOnWorker
class BaseCiWatcher(
    private val baseCiRepository: BaseCiRepository,
    private val taskReader: TaskReader,
    private val ciRuns: CiRuns,
    private val clock: Clock,
) {
    private val log: Logger = LoggerFactory.getLogger(javaClass)

    fun watch() {
        baseCiRepository.findToWatch(Instant.now(clock), BATCH).forEach { merged ->
            val task: Task = taskReader.read(merged.taskId)
            // 하나를 하지 못해도 다른 것을 본다.
            try {
                check(task, merged)
            } catch (e: Exception) {
                rethrowIfInterrupted(e)
                // 되풀이될 수 있어 stack trace는 남기지 않는다.
                log.warn("병합한 뒤의 CI를 읽지 못했다. 나중에 다시 한다: task={}, {}", task.id.value, e.toString())
                postpone(merged)
            }
        }
        // 같은 기준 branch는 한 번만 읽는다.
        baseCiRepository.findToRecover(Instant.now(clock), BATCH).map { taskReader.read(it.taskId) to it }.groupBy { (task, _) -> task.repository.key to task.baseBranch }.values.forEach { group ->
            checkRecovery(group.first().first, group.map { (_, merged) -> merged })
        }
    }

    // 하루 동안 읽지 못하면 그만둔다.
    private fun postpone(merged: MergedPullRequest) {
        val now: Instant = Instant.now(clock)
        val failingSince: Instant = baseCiRepository.postpone(merged.taskId, now, now.plus(RETRY_DELAY))
        if (failingSince.isBefore(now.minus(RETRY_LIMIT))) baseCiRepository.save(merged.taskId, merged.commit, AfterMerge.UNKNOWN, merged.since, nextCheckAt = null)
    }

    private fun check(task: Task, merged: MergedPullRequest) {
        val now: Instant = Instant.now(clock)
        val after: AfterMerge = AfterMerge.of(ciRuns.readPushStatus(task.repository, task.baseBranch, merged.commit), waited = Duration.between(merged.since, now))
        when (after) {
            AfterMerge.WATCHING -> baseCiRepository.markChecked(task.id, now.plus(INTERVAL))
            AfterMerge.FAILED -> {
                log.warn("병합한 뒤 기준 branch의 CI가 실패했다: task={}, commit={}", task.id.value, merged.commit)
                baseCiRepository.save(task.id, merged.commit, after, merged.since, now.plus(RECOVERY_INTERVAL))
            }
            else -> baseCiRepository.save(task.id, merged.commit, after, merged.since, nextCheckAt = null)
        }
    }

    // CI를 다시 돌려 통과했거나 뒤에 고친 commit이 통과했으면 풀린 것이다. 아니면 실패한 채로 두고, 병합한 지 오래됐으면 더 보지 않는다.
    private fun checkRecovery(task: Task, merged: List<MergedPullRequest>) {
        val now: Instant = Instant.now(clock)
        val recovered: Set<String> = try {
            ciRuns.findRecovered(task.repository, task.baseBranch, merged.map { it.commit }.toSet())
        } catch (e: Exception) {
            rethrowIfInterrupted(e)
            // 읽지 못했으면 모르는 것이다. 고쳐졌다고 적지도, 그만 보지도 않는다.
            log.warn("기준 branch의 CI를 읽지 못했다. 나중에 다시 한다: task={}, {}", task.id.value, e.toString())
            return merged.forEach { baseCiRepository.markChecked(it.taskId, now.plus(RECOVERY_INTERVAL)) }
        }
        val (fixed: List<MergedPullRequest>, broken: List<MergedPullRequest>) = merged.partition { it.commit in recovered }
        fixed.forEach { baseCiRepository.recover(it.taskId, now) }
        broken.forEach { baseCiRepository.markChecked(it.taskId, now.plus(RECOVERY_INTERVAL).takeIf { _ -> it.since.isAfter(now.minus(RECOVERY_LIMIT)) }) }
        if (fixed.isNotEmpty()) checkOthers(task, now)
    }

    // 하나가 풀렸으면 같은 branch의 다른 것도 풀렸을 수 있다. 보기를 그만둔 것까지 바로 묻는다. 다른 workflow가 실패한 것이면 아직 깨져 있다.
    private fun checkOthers(task: Task, now: Instant) {
        val others: List<MergedPullRequest> = baseCiRepository.findBroken(task, BATCH).ifEmpty { return }
        try {
            val recovered: Set<String> = ciRuns.findRecovered(task.repository, task.baseBranch, others.map { it.commit }.toSet())
            others.filter { it.commit in recovered }.forEach { baseCiRepository.recover(it.taskId, now) }
        } catch (e: Exception) {
            rethrowIfInterrupted(e)
            log.warn("같은 기준 branch에서 실패한 다른 PR의 CI를 읽지 못했다. 지켜보는 것은 볼 때가 되면 다시 본다: task={}, {}", task.id.value, e.toString())
        }
    }

    companion object {
        private const val BATCH = 20
        private val INTERVAL: Duration = Duration.ofMinutes(1)
        private val RETRY_DELAY: Duration = Duration.ofMinutes(10)
        private val RETRY_LIMIT: Duration = Duration.ofDays(1)

        // 실패한 것이 고쳐졌는지 보는 간격과 기간.
        val RECOVERY_INTERVAL: Duration = Duration.ofMinutes(10)
        private val RECOVERY_LIMIT: Duration = Duration.ofDays(7)
    }
}

// 병합한 뒤의 CI를 볼 PR.
class MergedPullRequest(
    val taskId: TaskId,
    // 기준 branch에 생긴 commit.
    val commit: String,
    // 병합한 때.
    val since: Instant,
)
