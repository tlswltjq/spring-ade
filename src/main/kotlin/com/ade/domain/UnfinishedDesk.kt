package com.ade.domain

import com.ade.ConditionalOnAppMode
import com.ade.storage.ProjectAuditRepository
import com.ade.storage.UnfinishedChangeRepository
import java.time.Clock
import java.time.Instant
import org.springframework.beans.factory.ObjectProvider
import org.springframework.stereotype.Component
import org.springframework.transaction.support.TransactionTemplate

// 보관본의 인계, 삭제, 만료와 프로젝트의 보관 설정. 프로젝트를 볼 수 있는지는 부르는 쪽이 ProjectAccess로 먼저 본다.
// 사람이 하는 것은 그때마다 GitHub에서 저장소의 관리자인지 다시 확인하고, 거절한 요청까지 project_audit에 남긴다.
@Component
@ConditionalOnAppMode
class UnfinishedDesk(
    private val repository: UnfinishedChangeRepository,
    private val auditRepository: ProjectAuditRepository,
    private val installationReader: InstallationReader,
    // key는 작업 공간의 폴더에 있어 worker를 끈 서버에는 없다.
    private val vault: ObjectProvider<UnfinishedVault>,
    private val clock: Clock,
    private val transactionTemplate: TransactionTemplate,
) {
    fun isKept(project: Project): Boolean = repository.isKept(project.id)

    fun findAll(taskId: TaskId): List<UnfinishedChange> = repository.findAll(taskId)

    // 끄면 새로 보관하지 않는다. 이미 보관한 것은 만료될 때까지 둔다.
    fun setKept(viewer: Viewer, token: UserToken, project: Project, kept: Boolean) {
        requireAdmin(viewer, token, project, "보관 설정")
        transactionTemplate.executeWithoutResult {
            repository.setKept(project.id, kept)
            audit(viewer, project, "SET_KEEP_UNFINISHED", if (kept) "켬" else "끔")
        }
    }

    // git apply로 적용할 patch.
    fun download(viewer: Viewer, token: UserToken, project: Project, taskId: TaskId, attemptId: AttemptId): ByteArray {
        val change: UnfinishedChange = read(project, taskId, attemptId)
        requireAdmin(viewer, token, project, "인계 ${attemptId.value}")
        fun refuse(reason: String): Nothing {
            audit(viewer, project, "REFUSE_UNFINISHED", "인계 ${attemptId.value}: $reason")
            throw UnfinishedUnavailableException(reason)
        }
        val sealed: ByteArray = repository.findContent(attemptId).takeIf { change.statusAt(Instant.now(clock)) == UnfinishedStatus.STORED }
            ?: refuse("보관 중인 변경분이 없습니다. 만료됐거나 삭제됐습니다.")
        val opener: UnfinishedVault = vault.ifAvailable ?: refuse("worker를 끈 서버에서는 보관본을 열 수 없습니다.")
        val plain: ByteArray = opener.open(sealed, UnfinishedKeeper.contextOf(change)) ?: refuse("보관본이 손상돼 열 수 없습니다.")
        audit(viewer, project, "DOWNLOAD_UNFINISHED", "작업 ${taskId.value}, 시도 ${attemptId.value}")
        return plain
    }

    fun delete(viewer: Viewer, token: UserToken, project: Project, taskId: TaskId, attemptId: AttemptId) {
        read(project, taskId, attemptId)
        requireAdmin(viewer, token, project, "삭제 ${attemptId.value}")
        transactionTemplate.executeWithoutResult {
            if (repository.discard(attemptId, UnfinishedStatus.DELETED)) audit(viewer, project, "DELETE_UNFINISHED", "작업 ${taskId.value}, 시도 ${attemptId.value}")
        }
    }

    fun expire() {
        val now: Instant = Instant.now(clock)
        for (change: UnfinishedChange in repository.findExpired(now)) {
            transactionTemplate.executeWithoutResult {
                if (repository.discard(change.attemptId, UnfinishedStatus.EXPIRED)) {
                    auditRepository.append("EXPIRE_UNFINISHED", "작업 ${change.taskId.value}, 시도 ${change.attemptId.value}", now, projectId = change.projectId)
                }
            }
        }
    }

    // 다른 작업이나 프로젝트의 것이면 없는 것과 같다.
    private fun read(project: Project, taskId: TaskId, attemptId: AttemptId): UnfinishedChange =
        repository.find(attemptId)?.takeIf { it.taskId == taskId && it.projectId == project.id } ?: throw ProjectNotFoundException()

    private fun requireAdmin(viewer: Viewer, token: UserToken, project: Project, request: String) {
        val isAdmin: Boolean = installationReader.readRepositories(viewer, token, project.repository.installationId)
            .any { it.repository.id == project.repository.id && it.isAdmin }
        if (isAdmin) return
        audit(viewer, project, "REFUSE_UNFINISHED", "$request: 저장소의 관리자가 아님")
        throw UnfinishedUnavailableException("저장소의 관리자만 할 수 있습니다.")
    }

    private fun audit(viewer: Viewer, project: Project, action: String, detail: String) =
        auditRepository.append(action, detail, Instant.now(clock), viewer.userId, project.id)
}
