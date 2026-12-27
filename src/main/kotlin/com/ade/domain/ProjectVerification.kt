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
