package com.ade.domain

import com.ade.storage.ProjectAuditRepository
import com.ade.storage.ProjectRepository
import com.ade.storage.isDeadlock
import java.time.Clock
import java.time.Instant
import java.util.UUID
import org.springframework.stereotype.Component
import org.springframework.transaction.support.TransactionSynchronizationManager
import org.springframework.transaction.support.TransactionTemplate

// 프로젝트의 상태를 바꾼다. 상태는 여기서만 바꾼다. 바꾼 사람과 이유를 함께 적는다.
// expectedVersion은 화면을 열 때의 version이다. 그사이 바뀌었으면 ProjectChangedException, 지금 상태에서 할 수 없으면 ProjectStateException이다.
@Component
class ProjectMover(
    private val projectRepository: ProjectRepository,
    private val auditRepository: ProjectAuditRepository,
    private val inquiryDesk: InquiryDesk,
    private val clock: Clock,
    private val transactionTemplate: TransactionTemplate,
) {
    fun startVerifying(id: ProjectId) = move(id, ProjectState.VERIFYING, "VERIFY", detail = "첫 설정을 확인한다", by = null)

    // 첫 설정의 확인이 끝났다. 그사이 막혔으면 그대로 둔다.
    fun finishVerifying(id: ProjectId) = change {
        if (lock(id).state == ProjectState.VERIFYING) move(id, ProjectState.DRAFT, "VERIFY_END", detail = "첫 설정의 확인이 끝났다", by = null)
    }

    // 확인에 성공한 설정으로 바꾸고 일을 맡기 시작한다. 확인했는지는 부르는 쪽이 본다. 일을 맡고 있지 않았으면 watchFrom부터 쓴 댓글에만 움직인다.
    fun activate(id: ProjectId, revisionId: RevisionId, expectedVersion: Int, watchFrom: Instant, by: UserId) = change {
        val project: Project = lock(id, expectedVersion)
        move(id, ProjectState.READY, "ACTIVATE", detail = "설정 ${revisionId.value}", by)
        projectRepository.setActiveRevision(id, revisionId)
        if (project.state != ProjectState.READY) projectRepository.startWatch(id, watchFrom)
    }

    fun pause(id: ProjectId, expectedVersion: Int, by: UserId) = change {
        if (lock(id, expectedVersion).state != ProjectState.READY) throw ProjectStateException(lock(id).state)
        move(id, ProjectState.PAUSED, "PAUSE", detail = "사람이 멈췄다", by)
    }

    // 멈춘 사이에 쓴 댓글에는 움직이지 않는다.
    fun resume(id: ProjectId, expectedVersion: Int, watchFrom: Instant, by: UserId) = change {
        if (lock(id, expectedVersion).state != ProjectState.PAUSED) throw ProjectStateException(lock(id).state)
        move(id, ProjectState.READY, "RESUME", detail = "다시 시작했다", by)
        projectRepository.startWatch(id, watchFrom)
    }

    // 진행 중인 일이 있으면 ProjectBusyException이다.
    fun archive(id: ProjectId, expectedVersion: Int, by: UserId) = change {
        lock(id, expectedVersion)
        if (projectRepository.countActive(id) > 0) throw ProjectBusyException()
        inquiryDesk.withdrawMergeQuestions(id)
        move(id, ProjectState.ARCHIVED, "ARCHIVE", detail = "보관했다", by)
    }

    // 보관한 것을 되살린다. 다시 확인하고 활성화해야 일을 맡는다. 쓰던 설정을 남기면 막혔다 풀릴 때 활성화한 것으로 보인다(unblock).
    fun restore(id: ProjectId, by: UserId) = change {
        move(id, ProjectState.DRAFT, "RESTORE", detail = "보관한 것을 되살렸다", by)
        projectRepository.setActiveRevision(id, null)
        // 전에 한 확인으로 활성화하지 못하게, 마지막 설정을 새 설정으로 한 번 더 적는다. 새 설정에는 확인한 기록이 없다.
        projectRepository.findLatestRevision(id)?.let { last ->
            val copyId = RevisionId("rev_" + UUID.randomUUID().toString().replace("-", ""))
            projectRepository.append(ProjectRevision(copyId, id, last.number + 1, last.settings, last.runtime, by, Instant.now(clock)))
        }
    }

    // 저장소를 볼 권한을 잃었다. 보관했거나 이미 막힌 것은 그대로 두고 false다.
    fun block(id: ProjectId, reason: String): Boolean = change {
        val state: ProjectState = lock(id).state
        if (state == ProjectState.BLOCKED || state == ProjectState.ARCHIVED) return@change false
        move(id, ProjectState.BLOCKED, "BLOCK", detail = reason, by = null, blockedReason = reason)
        true
    }

    // 권한을 되찾은 것을 확인했다. 사람이 다시 시작할 때까지 일을 맡지 않는다.
    fun unblock(id: ProjectId, by: UserId) = change {
        val project: Project = lock(id)
        if (project.state != ProjectState.BLOCKED) throw ProjectStateException(project.state)
        move(id, if (project.activeRevisionId == null) ProjectState.DRAFT else ProjectState.PAUSED, "UNBLOCK", detail = "권한을 되찾았다", by)
    }

    // 작업을 꺼내거나 끝내는 쪽은 작업을 잠근 뒤 프로젝트를, 댓글을 접수하는 쪽은 프로젝트를 잠근 뒤 작업을 본다. 둘 사이에 이것이 끼면 셋이 서로를 기다린다.
    // 그러면 MySQL이 바꾼 것이 가장 적은 이것을 끊는다. 아무것도 바뀌지 않았으므로 처음부터 다시 한다. 부르는 쪽이 연 트랜잭션이면 그 쪽의 것까지 되돌려져 다시 할 수 없다.
    private fun <T> change(work: () -> T): T {
        repeat(DEADLOCK_RETRIES) {
            try {
                return runInTransaction(work)
            } catch (e: RuntimeException) {
                if (TransactionSynchronizationManager.isActualTransactionActive() || !isDeadlock(e)) throw e
            }
        }
        return runInTransaction(work)
    }

    @Suppress("UNCHECKED_CAST")
    private fun <T> runInTransaction(work: () -> T): T = transactionTemplate.execute { work() } as T

    private fun lock(id: ProjectId, expectedVersion: Int? = null): Project {
        val project: Project = projectRepository.lock(id) ?: throw ProjectNotFoundException()
        if (expectedVersion != null && project.version != expectedVersion) throw ProjectChangedException()
        return project
    }

    private fun move(id: ProjectId, next: ProjectState, action: String, detail: String, by: UserId?, blockedReason: String? = null) = transactionTemplate.executeWithoutResult {
        val now: ProjectState = lock(id).state
        if (!now.canMoveTo(next)) throw ProjectStateException(now)
        projectRepository.move(id, next, blockedReason)
        auditRepository.append(action, detail, Instant.now(clock), by, id)
    }

    companion object {
        private const val DEADLOCK_RETRIES = 5
    }
}
