package com.ade.domain

import com.ade.ConditionalOnAppMode
import com.ade.storage.ProjectAuditRepository
import com.ade.storage.ProjectRepository
import com.ade.storage.VerificationRepository
import java.time.Clock
import java.time.Instant
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import org.springframework.stereotype.Component
import org.springframework.transaction.support.TransactionTemplate

// 프로젝트의 설정을 확인하는 줄. 맡기고, 꺼내고, 끝내고, 취소한다. 실행은 VerificationRunner가 한다.
// 상태를 바꾸기 전에 늘 프로젝트부터 잠근다. 새 설정을 맡기는 것과 전의 확인이 끝나는 것이 겹쳐도 차례대로 된다.
// 이미 끝난 확인은 다시 바꾸지 않는다(VerificationRepository.end). 취소했거나 새 설정에 밀려난 확인이 늦게 끝나도 아무것도 바뀌지 않는다.
@Component
@ConditionalOnAppMode
class VerificationQueue(
    private val projectRepository: ProjectRepository,
    private val verificationRepository: VerificationRepository,
    private val auditRepository: ProjectAuditRepository,
    private val projectMover: ProjectMover,
    private val clock: Clock,
    private val transactionTemplate: TransactionTemplate,
) {
    // 돌고 있는 확인을 빨리 멈추는 신호. 멈췄는지는 DB가 정한다.
    private val signals = ConcurrentHashMap<VerificationId, CancelSignal>()

    // 마지막으로 저장한 설정만 확인한다. 같은 설정을 확인하고 있으면 그것을 돌려주고, 전의 설정을 확인하고 있으면 그만두게 한다.
    // activate면 통과한 뒤 바로 그 설정으로 일을 맡기 시작한다(ProjectActivator.activateIfRequested).
    fun submit(projectId: ProjectId, revisionId: RevisionId, by: UserId, activate: Boolean = false): ProjectVerification {
        val replaced: MutableList<VerificationId> = mutableListOf()
        val submitted: ProjectVerification = checkNotNull(
            transactionTemplate.execute {
                val project: Project = projectRepository.lock(projectId) ?: throw ProjectNotFoundException()
                if (project.state in CLOSED) throw ProjectStateException(project.state)
                if (projectRepository.findRevision(revisionId)?.projectId != projectId) throw RevisionNotFoundException()
                if (projectRepository.findLatestRevision(projectId)?.id != revisionId) throw ProjectChangedException()

                val (same: List<ProjectVerification>, older: List<ProjectVerification>) = verificationRepository.findActive(projectId).partition { it.revisionId == revisionId }
                older.forEach { verificationRepository.end(it.id, VerificationStatus.CANCELED, "새 설정을 확인하느라 그만두었습니다.", now()) }
                replaced += older.map { it.id }
                // 확인만 시킨 것이 돌고 있으면 거기에 더한다.
                if (activate) same.filter { it.activateBy == null }.forEach { verificationRepository.setActivateBy(it.id, by) }
                val verification: ProjectVerification = same.firstOrNull()?.let { checkNotNull(verificationRepository.find(projectId, it.id)) } ?: append(projectId, revisionId, by, activate)
                if (project.state == ProjectState.DRAFT) projectMover.startVerifying(projectId)
                verification
            },
        )
        replaced.forEach { signals[it]?.send() }
        return submitted
    }

    private fun append(projectId: ProjectId, revisionId: RevisionId, by: UserId, activate: Boolean): ProjectVerification {
        val id = VerificationId("ver_" + UUID.randomUUID().toString().replace("-", ""))
        val verification = ProjectVerification(id, revisionId, VerificationStatus.QUEUED, null, null, null, createdAt = now(), startedAt = null, endedAt = null, activateBy = by.takeIf { activate })
        verificationRepository.append(verification)
        // 저장소의 명령을 실행하는 것을 누가 승인했는지 남긴다.
        auditRepository.append("VERIFY_REQUEST", "설정 ${revisionId.value}, 확인 ${id.value}", verification.createdAt, by, projectId)
        return verification
    }

    // 이미 끝났으면 그대로 둔다.
    fun cancel(projectId: ProjectId, id: VerificationId) {
        transactionTemplate.executeWithoutResult {
            projectRepository.lock(projectId) ?: throw ProjectNotFoundException()
            if (verificationRepository.find(projectId, id) == null) throw VerificationNotFoundException()
            if (verificationRepository.end(id, VerificationStatus.CANCELED, "사람이 취소했습니다.", now())) settle(projectId)
        }
        signals[id]?.send()
    }

    // 보관하거나 막힌 프로젝트의 것을 모두 그만두게 한다. 프로젝트의 상태는 부르는 쪽이 바꾼다. 부르는 쪽의 트랜잭션 안에서 부른다.
    fun cancelAll(projectId: ProjectId, reason: String) {
        for (verification: ProjectVerification in verificationRepository.findActive(projectId)) {
            verificationRepository.end(verification.id, VerificationStatus.CANCELED, reason, now())
            signals[verification.id]?.send()
        }
    }

    // 가장 오래 기다린 것을 꺼낸다. 없으면 null이다. 다 하면 finish를 부른다.
    fun claim(): ClaimedVerification? {
        while (true) {
            val next: ProjectVerification = verificationRepository.findNext() ?: return null
            val revision: ProjectRevision = checkNotNull(projectRepository.findRevision(next.revisionId))
            // RUNNING으로 보이기 전에 연다. 그래야 RUNNING을 보고 온 취소가 신호를 놓치지 않는다.
            val cancel: CancelSignal = CancelSignal().also { signals[next.id] = it }
            var project: Project? = null
            try {
                project = transactionTemplate.execute { start(next, revision) }
            } finally {
                if (project == null) signals.remove(next.id)
            }
            if (project != null) return ClaimedVerification(next.id, project, revision, cancel)
        }
    }

    // 그사이 취소했거나 막혔으면 null이다.
    private fun start(next: ProjectVerification, revision: ProjectRevision): Project? {
        val project: Project = checkNotNull(projectRepository.lock(revision.projectId))
        if (project.state in CLOSED) {
            verificationRepository.end(next.id, VerificationStatus.CANCELED, "프로젝트가 막혔거나 보관되어 확인하지 않았습니다.", now())
            return null
        }
        return project.takeIf { verificationRepository.start(next.id, now()) }
    }

    fun finish(claimed: ClaimedVerification, result: VerificationResult) {
        val status: VerificationStatus = if (result.passed) VerificationStatus.SUCCEEDED else VerificationStatus.FAILED
        transactionTemplate.executeWithoutResult {
            projectRepository.lock(claimed.project.id)
            if (verificationRepository.end(claimed.id, status, result.reason, now(), result.baseCommit, result.imageDigest)) settle(claimed.project.id)
        }
    }

    // 꺼낸 것을 다 했거나 하다가 멈췄다. 신호를 닫는다.
    fun close(claimed: ClaimedVerification) {
        signals.remove(claimed.id)
    }

    // 서버가 멈췄거나 끝을 저장하지 못해 RUNNING으로 남은 것을 끝내고 그 수를 돌려준다. 도는 것이 없을 때만 부른다. 다시 실행하지 않는다. 사람이 다시 맡긴다.
    fun finishInterrupted(): Int = verificationRepository.findRunning().count { running ->
        val projectId: ProjectId = checkNotNull(projectRepository.findRevision(running.revisionId)).projectId
        checkNotNull(
            transactionTemplate.execute {
                projectRepository.lock(projectId)
                verificationRepository.end(running.id, VerificationStatus.INTERRUPTED, "확인하는 중에 서버가 멈췄습니다. 다시 확인해 주세요.", now()).also { if (it) settle(projectId) }
            },
        )
    }

    // 확인하는 것이 더 없으면 첫 설정을 확인하던 프로젝트를 초안으로 돌린다.
    private fun settle(projectId: ProjectId) {
        if (verificationRepository.findActive(projectId).isEmpty()) projectMover.finishVerifying(projectId)
    }

    private fun now(): Instant = Instant.now(clock)

    companion object {
        // 저장소의 명령을 실행하지 않는 상태.
        private val CLOSED: Set<ProjectState> = setOf(ProjectState.BLOCKED, ProjectState.ARCHIVED)
    }
}
