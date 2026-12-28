package com.ade.domain

import java.time.Instant

// 설정대로 검증이 도는지 격리한 container에서 확인한 것. PR이나 댓글은 만들지 않는다.
class ProjectVerification(
    val id: VerificationId,
    val revisionId: RevisionId,
    val status: VerificationStatus,
    // 확인한 commit과 image. 시작하기 전이면 없다.
    val baseCommit: String?,
    val imageDigest: String?,
    // 통과하지 못한 이유와 출력의 끝.
    val reason: String?,
    val createdAt: Instant,
    val startedAt: Instant?,
    val endedAt: Instant?,
    // 통과하면 바로 이 설정으로 일을 맡기 시작하라고 시킨 사람. 확인만 시켰으면 없다.
    val activateBy: UserId? = null,
    // 지금 실행하는 검증. 실행 중이 아니거나 아직 준비하고 있으면 없다.
    val progress: CheckProgress? = null,
)

@JvmInline
value class VerificationId(val value: String)

enum class VerificationStatus {
    QUEUED,
    RUNNING,
    SUCCEEDED,
    FAILED,
    CANCELED,
    // 실행하다가 서버가 멈췄다.
    INTERRUPTED,
    ;

    val isEnded: Boolean get() = this != QUEUED && this != RUNNING
}

// 확인 하나가 쓰는 작업 공간. 기준 branch의 commit을 그대로 꺼낸 것이다.
class VerificationWorkspace(
    val workspace: Workspace,
    val baseCommit: String,
)

// 확인할 작업 공간을 만들고 지운다. 구현은 storage에 둔다. 작업의 작업 공간(WorkspaceManager)과 폴더를 나눈다.
interface VerificationWorkspaces {
    // 기준 branch의 최신 commit을 새 폴더에 꺼낸다. 확인은 하나씩 하므로 남아 있는 것은 모두 지난번에 끊긴 것이고, 먼저 지운다.
    // 받지 못하면 TaskPreparationException이다.
    fun prepare(id: VerificationId, repository: RepositoryRef, baseBranch: String): VerificationWorkspace

    fun remove(id: VerificationId, repository: RepositoryRef)
}

// 꺼낸 확인.
class ClaimedVerification(
    val id: VerificationId,
    val project: Project,
    val revision: ProjectRevision,
    // 사람이 취소하거나 새 설정의 확인을 맡기면 온다.
    val cancel: CancelSignal,
) : ContainerOwner {
    override val containerId: String get() = id.value
    override val containerLabels: List<String> get() = listOf("ade.verification=${id.value}")
}

// 확인의 끝. 취소를 받아 멈췄으면 만들지 않는다. DB에는 이미 끝난 것으로 적혀 있다.
class VerificationResult(
    val passed: Boolean,
    val baseCommit: String?,
    val imageDigest: String?,
    val reason: String? = null,
)

// 그 id의 확인이 이 프로젝트에 없다.
class VerificationNotFoundException : RuntimeException()

// 그 id의 설정이 이 프로젝트에 없다.
class RevisionNotFoundException : RuntimeException()
