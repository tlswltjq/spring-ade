package com.ade.domain

import java.time.Instant

// 구현 시간이 초과된 시도가 남긴 미완성 변경분의 기록.
class UnfinishedChange(
    val attemptId: AttemptId,
    val taskId: TaskId,
    val projectId: ProjectId,
    val status: UnfinishedStatus,
    val reason: String?,
    val baseCommit: String?,
    val sizeBytes: Int,
    val createdAt: Instant,
    val expiresAt: Instant?,
) {
    // 만료 시각이 지났으면 아직 지우지 않았어도 내려받을 수 없다.
    fun statusAt(now: Instant): UnfinishedStatus = if (status == UnfinishedStatus.STORED && expiresAt?.isAfter(now) != true) UnfinishedStatus.EXPIRED else status
}

enum class UnfinishedStatus {
    STORED,
    NO_CHANGES,
    // 보관할 수 없는 것이 섞였거나 용량을 넘었다.
    REJECTED,
    // 읽거나 저장하다 실패했다.
    FAILED,
    EXPIRED,
    DELETED,
}

// 작업 공간에서 모은 변경분.
sealed interface CollectedChanges {
    object None : CollectedChanges

    // 일부만 담으면 전부인 줄 알 수 있어 하나라도 담을 수 없으면 전부 담지 않는다.
    class Rejected(val reason: String) : CollectedChanges

    class Failed(val reason: String) : CollectedChanges

    // patch는 baseCommit에 git apply로 적용한다.
    class Patch(val baseCommit: String, val patch: String) : CollectedChanges
}

// 보관본의 암호화. context는 함께 확인할 값이라, 다른 기록의 것으로 바꿔 넣으면 열리지 않는다. 구현은 storage에 둔다.
interface UnfinishedVault {
    fun seal(plain: ByteArray, context: String): ByteArray

    // 손상됐거나 key가 달라 열 수 없으면 null이다.
    fun open(sealed: ByteArray, context: String): ByteArray?
}

// 보관본을 인계하거나 설정을 바꿀 수 없다. reason은 화면에 보여 준다.
class UnfinishedUnavailableException(val reason: String) : RuntimeException(reason)
