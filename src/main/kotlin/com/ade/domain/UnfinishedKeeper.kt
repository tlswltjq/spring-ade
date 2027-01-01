package com.ade.domain

import com.ade.ConditionalOnWorker
import com.ade.storage.UnfinishedChangeRepository
import com.ade.storage.isDatabaseOutage
import java.time.Duration
import java.time.Instant
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Component

// 구현 시간이 초과된 작업의 변경분을 작업 공간을 지우기 전에 보관한다. 프로젝트에서 켠 경우에만, PR을 열기 전의 이슈 구현만이다.
@Component
@ConditionalOnWorker
class UnfinishedKeeper(
    private val repository: UnfinishedChangeRepository,
    private val workspaceManager: WorkspaceManager,
    private val vault: UnfinishedVault,
    private val serverSecrets: ServerSecrets,
    private val outageWaiter: OutageWaiter,
) {
    private val log: Logger = LoggerFactory.getLogger(javaClass)

    // 보관할 일이 아니면 null이다. 읽지 못해도 원래의 실패는 그대로 저장해야 하므로 예외를 던지지 않는다.
    fun collect(task: Task): CollectedChanges? {
        val projectId: ProjectId = task.projectId ?: return null
        if (task.kind != TaskKind.CHANGE || task.fixNumber != 0 || task.prUrl != null) return null
        return try {
            if (!outageWaiter.run { repository.isKept(projectId) }) return null
            if (!workspaceManager.exists(task)) return CollectedChanges.None
            val collected: CollectedChanges = workspaceManager.collectUnfinished(task, MAX_ATTEMPT_BYTES)
            if (collected is CollectedChanges.Patch && serverSecrets.mask(collected.patch) != collected.patch) {
                CollectedChanges.Rejected("인증 정보로 의심되는 내용이 있습니다.")
            } else {
                collected
            }
        } catch (e: Exception) {
            rethrowIfInterrupted(e)
            log.warn("미완성 변경분을 읽지 못했다: task={}", task.id.value, e)
            CollectedChanges.Failed("서버가 작업 공간의 변경분을 읽지 못했습니다.")
        }
    }

    // 시도를 끝내는 트랜잭션 안에서 부른다.
    fun save(task: Task, attemptId: AttemptId, collected: CollectedChanges, now: Instant) {
        val projectId: ProjectId = checkNotNull(task.projectId)
        // 실행하는 사이에 껐으면 보관하지 않는다.
        if (!repository.lockKept(projectId)) return

        fun record(status: UnfinishedStatus, reason: String? = null) =
            repository.insert(UnfinishedChange(attemptId, task.id, projectId, status, reason, null, 0, now, null), content = null)

        when (collected) {
            CollectedChanges.None -> record(UnfinishedStatus.NO_CHANGES)
            is CollectedChanges.Rejected -> record(UnfinishedStatus.REJECTED, collected.reason)
            is CollectedChanges.Failed -> record(UnfinishedStatus.FAILED, collected.reason)
            is CollectedChanges.Patch -> {
                val plain: ByteArray = collected.patch.toByteArray()
                if (repository.findStoredBytes(projectId, now) + plain.size > MAX_PROJECT_BYTES) {
                    record(UnfinishedStatus.REJECTED, "프로젝트의 보관 용량(${MAX_PROJECT_BYTES shr 20}MiB)을 넘습니다.")
                    return
                }
                try {
                    val change = UnfinishedChange(attemptId, task.id, projectId, UnfinishedStatus.STORED, null, collected.baseCommit, plain.size, now, now.plus(KEPT_FOR))
                    repository.insert(change, vault.seal(plain, contextOf(change)))
                } catch (e: Exception) {
                    // DB에 닿지 않으면 트랜잭션을 통째로 다시 한다.
                    if (isDatabaseOutage(e)) throw e
                    log.warn("미완성 변경분을 저장하지 못했다: task={}", task.id.value, e)
                    record(UnfinishedStatus.FAILED, "서버가 변경분을 저장하지 못했습니다.")
                }
            }
        }
    }

    companion object {
        private const val MAX_ATTEMPT_BYTES = 5 * 1024 * 1024
        private const val MAX_PROJECT_BYTES = 50L * 1024 * 1024
        private val KEPT_FOR: Duration = Duration.ofHours(24)

        // 암호문을 이 기록에 묶는다.
        fun contextOf(change: UnfinishedChange): String = "${change.projectId.value}/${change.attemptId.value}/${change.baseCommit}"
    }
}
